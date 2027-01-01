/*
 * Copyright 2026 Yorel.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.yorel.muxon.integration.scaleout;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.DatacenterCapacitySummary;
import com.yorel.muxon.api.model.DatacenterCreate;
import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.DatacenterUpdate;
import com.yorel.muxon.api.model.ResourceLimits;
import com.yorel.muxon.api.model.TenantDatacenterGrant;
import com.yorel.muxon.api.model.VmResizeRequest;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.DatacentersService;
import com.yorel.muxon.services.TenantDatacenterGrantService;
import com.yorel.muxon.services.VmDayTwoService;
import com.yorel.muxon.services.alerts.AlertCondition;
import com.yorel.muxon.services.alerts.AlertConditions;
import com.yorel.muxon.services.alerts.AlertRule;
import com.yorel.muxon.services.capacity.DatacenterCapacityService;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.web.exceptions.CapacityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** What a datacenter gives out and guarantees, on PostgreSQL and a simulated Proxmox cluster. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class CapacityTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofSeconds(60);
  private static final int GIB = 1024;

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private PlacementStore store;
  @Autowired private VmPlacement placement;
  @Autowired private DatacentersService datacenters;
  @Autowired private TenantDatacenterGrantService grants;
  @Autowired private DatacenterCapacityService capacity;
  @Autowired private VmDayTwoService dayTwo;
  @Autowired private VmRepository vms;
  @Autowired private AlertConditions alerts;
  @Autowired private PlatformTransactionManager transactions;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofMillis(300));
  private SimulatedDatacenter datacenter;

  /** Three servers with 100 GB for VMs and 16 threads each. */
  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    datacenter = new SimulatedDatacenter(core, proxmox);
    db.update(
        "UPDATE nodes SET mem_mb = ?, cpu_total = 16 WHERE provider_id = ?",
        101 * GIB,
        datacenter.providerId);
    settings(new DatacenterSettings().hostMemoryMb((long) GIB));
  }

  @AfterEach
  void stop() {
    proxmox.close();
  }

  private DatacenterSettings settings(DatacenterSettings settings) {
    return datacenters.updateDatacenterSettings(datacenter.datacenterId, settings);
  }

  private void overcommit(boolean allowed) {
    settings(new DatacenterSettings().memoryOvercommitAllowed(allowed));
  }

  private UUID vm(String name, int memoryGib) {
    UUID vm = datacenter.storeVm(name);
    db.update(
        "UPDATE vms SET spec = ?::jsonb WHERE id = ?",
        "{\"compute\":{\"cpus\":2,\"memorySizeMb\":" + memoryGib * GIB + "}}",
        vm);
    return vm;
  }

  private UUID vmOn(String node, String name, int memoryGib) {
    UUID vm = vm(name, memoryGib);
    db.update(
        "UPDATE vms SET status = 'STOPPED', external_id = ?, node_id ="
            + " (SELECT id FROM nodes WHERE provider_id = ? AND name = ?) WHERE id = ?",
        String.valueOf(Math.abs(vm.hashCode())),
        datacenter.providerId,
        node,
        vm);
    return vm;
  }

  private void check(UUID... wanted) {
    placement.check(datacenter.grantId, List.of(wanted), true);
  }

  private void fill(int leftGib) {
    for (String node : FakePveCluster.NODES) {
      vmOn(node, "full-" + node, 100 - leftGib);
    }
  }

  private void limits(Integer cpus, Integer memoryGb) {
    grants.updateTenantDatacenterGrant(
        datacenter.tenantId,
        datacenter.datacenterId,
        new TenantDatacenterGrant()
            .limits(new ResourceLimits().maxCpus(cpus).maxMemoryGb(memoryGb)));
  }

  private void share(int cpuPercent, int memoryPercent) {
    capacity.change(
        datacenter.datacenterId,
        () ->
            db.update(
                "UPDATE tenant_datacenter_grants SET guaranteed_cpu_percent = ?,"
                    + " guaranteed_memory_percent = ? WHERE id = ?",
                cpuPercent,
                memoryPercent,
                datacenter.grantId));
  }

  private <T> T read(Supplier<T> reading) {
    return new TransactionTemplate(transactions).execute(status -> reading.get());
  }

  // The switch

  @Test
  void aDatacenterFromBeforeTheUpgradeAllowsOvercommit() {
    fill(0);

    assertTrue(
        datacenters.getDatacenterSettings(datacenter.datacenterId).getMemoryOvercommitAllowed());
    assertDoesNotThrow(() -> check(vm("web", 16)));
  }

  @Test
  void aNewDatacenterDoesNot() {
    UUID cluster = UUID.randomUUID();
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'second')",
        cluster,
        datacenter.providerId);

    var created =
        read(
            () ->
                datacenters.createDatacenter(
                    new DatacenterCreate().name("new-" + cluster).nodeClusterId(cluster)));
    assertFalse(created.getSettings().getMemoryOvercommitAllowed());

    // Leaving the setting out keeps it, and a ratio of the Enterprise edition stays too.
    datacenters.updateDatacenter(
        created.getId(),
        new DatacenterUpdate().settings(new DatacenterSettings().vmClasses(List.of("small"))));
    assertFalse(datacenters.getDatacenterSettings(created.getId()).getMemoryOvercommitAllowed());
    db.update("UPDATE datacenters SET memory_ratio = 1.5 WHERE id = ?", created.getId());
    datacenters.updateDatacenterSettings(
        created.getId(), new DatacenterSettings().memoryOvercommitAllowed(true));
    assertEquals(
        1.5,
        db.queryForObject(
            "SELECT memory_ratio FROM datacenters WHERE id = ?", Double.class, created.getId()));
    assertNull(
        read(() -> datacenters.getDatacenterForTenant(created.getId()))
            .getSettings()
            .getMemoryOvercommitAllowed());
  }

  @Test
  void withoutOvercommitAFullDatacenterRefusesVms() {
    fill(10);
    overcommit(false);

    assertDoesNotThrow(() -> check(vm("fits", 10)));
    NoNodeFitsException refused =
        assertThrows(NoNodeFitsException.class, () -> check(vm("web", 11)));
    assertEquals(
        "No server can run the VM \"web\": the datacenter has no room for a VM with this much"
            + " memory.",
        refused.refusal().textForTenant());
    // Two of three fit each on a server of their own, and the fourth on none.
    assertThrows(
        NoNodeFitsException.class, () -> check(vm("a", 10), vm("b", 10), vm("c", 10), vm("d", 10)));
  }

  @Test
  void aWorkerBuildsOneOfTwoVmsForTheLastPlace() throws Exception {
    fill(1);
    db.update(
        "DELETE FROM vms WHERE tenant_datacenter_grant_id = ? AND name <> 'full-pve1'",
        datacenter.grantId);
    db.update("DELETE FROM nodes WHERE provider_id = ? AND name <> 'pve1'", datacenter.providerId);
    overcommit(false);
    List<UUID> both = List.of(vm("first", 1), vm("second", 1));
    both.forEach(vm -> check(vm));
    try (var worker = new OrchestratorProcess(core.getEnvironment()).awaitStart()) {
      both.forEach(vm -> datacenter.send("VM_CREATE_COMMAND", vm));
      Waiting.until(
          "one VM to be built and the other to be refused",
          PATIENCE,
          () -> {
            Set<String> statuses = new HashSet<>();
            both.forEach(vm -> statuses.add(datacenter.status(vm)));
            return statuses.equals(Set.of("ACTIVE", "ERROR"));
          },
          worker::log);
    }
    assertEquals(1, proxmox.vmNames().size());
  }

  // A resize

  @Test
  void aResizeNeedsRoomOnItsServerAndHoldsIt() {
    fill(10);
    UUID vm = vmOn("pve1", "db", 2);
    overcommit(false);

    assertThrows(
        NoNodeFitsException.class,
        () -> dayTwo.resize(datacenter.tenantId, vm, new VmResizeRequest().memorySizeMb(11 * GIB)));
    assertNull(db.queryForObject("SELECT reserved_spec FROM vms WHERE id = ?", String.class, vm));

    db.update("DELETE FROM nodes WHERE provider_id = ? AND name <> 'pve1'", datacenter.providerId);
    assertDoesNotThrow(() -> check(vm("fits", 8)));
    db.update(
        "UPDATE vms SET reserved_spec = jsonb_set(spec, '{compute,memorySizeMb}', '10240')"
            + " WHERE id = ?",
        vm);
    assertThrows(NoNodeFitsException.class, () -> check(vm("web", 1)));
  }

  @Test
  void aServerThatIsOverTheLimitOnlyRefusesGrowth() {
    vmOn("pve1", "big", 150);
    UUID vm = vmOn("pve1", "db", 8);
    overcommit(false);

    VmEntity stored = vms.findById(vm).orElseThrow();
    String now = "{\"compute\":{\"cpus\":2,\"memorySizeMb\":8192}}";
    TransactionTemplate transaction = new TransactionTemplate(transactions);
    transaction.executeWithoutResult(
        status -> placement.checkSize(stored, now, now.replace("8192", "4096")));
    assertThrows(
        NoNodeFitsException.class,
        () ->
            transaction.executeWithoutResult(
                status -> placement.checkSize(stored, now, now.replace("8192", "8193"))));
  }

  // The summary

  @Test
  void theSummaryMarksLimitsAboveTheHardware() {
    vmOn("pve1", "db", 20);
    limits(null, 301);

    DatacenterCapacitySummary summary = capacity.summary(datacenter.datacenterId);

    assertEquals(3, summary.getServerCount());
    assertEquals(303.0 * GIB, summary.getMemory().getInstalled());
    assertEquals(300.0 * GIB, summary.getMemory().getUsable());
    assertEquals(20.0 * GIB, summary.getMemory().getGiven());
    assertEquals(301.0 * GIB, summary.getMemory().getLimits());
    assertTrue(summary.getMemory().getLimitsExceedHardware());
    assertEquals(1, summary.getCpu().getTenantsWithoutLimit());
    assertFalse(summary.getCpu().getLimitsExceedHardware());
    assertEquals(48.0, summary.getCpu().getUsable());
    // Core alone guarantees nothing.
    assertNull(summary.getMemory().getGuaranteed());
  }

  // Guarantees

  @Test
  void guaranteesStayWithinTheHardware() {
    limits(40, 400);
    assertThrows(ResponseStatusException.class, () -> share(0, 50));
    overcommit(false);
    CapacityException refused = assertThrows(CapacityException.class, () -> share(0, 76));
    assertEquals("CAPACITY_EXCEEDED", refused.getCode());
    assertTrue(refused.getMessage().contains("300 GB of memory are left"), refused.getMessage());

    share(50, 75);
    TenantDatacenterGrant shown =
        read(() -> grants.getTenantDatacenterGrant(datacenter.tenantId, datacenter.datacenterId));
    assertEquals(20.0, shown.getGuarantee().getCpus());
    assertEquals(300L * GIB, shown.getGuarantee().getMemoryMb());

    // What they depend on cannot be taken away by another way.
    assertThrows(CapacityException.class, () -> limits(40, 410));
    assertThrows(ResponseStatusException.class, () -> limits(null, 400));
    assertThrows(ResponseStatusException.class, () -> overcommit(true));
    assertThrows(
        CapacityException.class, () -> settings(new DatacenterSettings().hostMemoryMb(2L * GIB)));
    limits(40, 300);
  }

  @Test
  void twoAdministratorsCannotGiveAwayTheSameCapacity() {
    overcommit(false);
    limits(10, 200);
    UUID otherTenant = UUID.randomUUID();
    UUID otherGrant = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", otherTenant, "t-" + otherTenant);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id, limits)"
            + " VALUES (?, ?, ?, '{\"maxMemoryGb\": 200}')",
        otherGrant,
        otherTenant,
        datacenter.datacenterId);

    AtomicInteger refused = new AtomicInteger();
    CountDownLatch start = new CountDownLatch(1);
    List<CompletableFuture<Void>> both =
        List.of(datacenter.grantId, otherGrant).stream()
            .map(
                grant ->
                    CompletableFuture.runAsync(
                        () -> {
                          try {
                            start.await();
                            capacity.change(
                                datacenter.datacenterId,
                                () ->
                                    db.update(
                                        "UPDATE tenant_datacenter_grants SET"
                                            + " guaranteed_memory_percent = 100 WHERE id = ?",
                                        grant));
                          } catch (CapacityException e) {
                            refused.incrementAndGet();
                          } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                          }
                        }))
            .toList();
    start.countDown();
    both.forEach(CompletableFuture::join);

    assertEquals(1, refused.get());
  }

  @Test
  void aGuaranteeThatIsNotCoveredAnyMoreRaisesAnAlert() {
    overcommit(false);
    limits(10, 240);
    share(0, 100);
    assertEquals(List.of(), guaranteeAlerts());

    db.update("DELETE FROM nodes WHERE provider_id = ? AND name = 'pve3'", datacenter.providerId);

    assertEquals(
        List.of(
            "Datacenter dc-"
                + datacenter.datacenterId
                + " guarantees more to tenants than its servers have. Missing: 40 GB of memory"),
        guaranteeAlerts());
    // It can still be made smaller.
    assertDoesNotThrow(() -> share(0, 90));
  }

  private List<String> guaranteeAlerts() {
    return alerts.current(Instant.now()).stream()
        .filter(alert -> alert.rule() == AlertRule.GUARANTEES_NOT_COVERED)
        .map(AlertCondition::message)
        .toList();
  }

  // The hypervisor

  @Test
  void theHypervisorLearnsOfGuaranteesAndForgetsThem() {
    limits(40, 100);
    UUID vm = datacenter.storeVm("web");
    try (var worker =
        new OrchestratorProcess(core.getEnvironment(), "muxon.capacity.tuning-interval-ms=500")
            .awaitStart()) {
      datacenter.send("VM_CREATE_COMMAND", vm);
      datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);
      db.update("UPDATE jobs SET status = 'COMPLETED' WHERE target_entity_id = ?", vm);
      assertEquals(Map.of(), proxmox.tuningOf("web"));
      assertEquals(List.of(), store.vmsToTune());

      db.update("UPDATE datacenters SET memory_ratio = 1.5 WHERE id = ?", datacenter.datacenterId);
      share(100, 100);
      awaitTuning(Map.of("cpuunits", "101", "balloon", "512"), worker);
      share(50, 50);
      awaitTuning(Map.of("cpuunits", "51", "balloon", "256"), worker);

      // A snapshot brought back older settings.
      new TransactionTemplate(transactions).executeWithoutResult(status -> vms.forgetTuning(vm));
      assertEquals(1, store.vmsToTune().size());
      share(0, 0);
      awaitTuning(Map.of(), worker);
      Waiting.until(
          "nothing to be left to do", PATIENCE, () -> store.vmsToTune().isEmpty(), worker::log);
    }
  }

  private void awaitTuning(Map<String, String> wanted, OrchestratorProcess worker) {
    Waiting.until(
        "the VM to have " + wanted,
        PATIENCE,
        () -> proxmox.tuningOf("web").equals(wanted),
        () -> proxmox.tuningOf("web") + "\n" + worker.log());
  }
}
