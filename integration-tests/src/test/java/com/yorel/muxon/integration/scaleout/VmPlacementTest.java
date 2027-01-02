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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmPlacementGroup;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.DeviceNeed;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.GroupState;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PolicyRule;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.DatacentersService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.usage.ProviderUsageRefresher;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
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

/** Placement rules on PostgreSQL, from the check of the API to a simulated Proxmox cluster. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VmPlacementTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofSeconds(60);

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private PlacementStore store;
  @Autowired private VmPlacement placement;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofMillis(300));
  private SimulatedDatacenter datacenter;
  private static OrchestratorProcess worker;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    proxmox.setCpuFlags("pve3", "fpu sse4_2 avx2 avx512f");
    proxmox.mapPciDevice("l40s", "pve2", "0000:41:00.0");
    datacenter = new SimulatedDatacenter(core, proxmox);
  }

  @AfterEach
  void stop() {
    proxmox.close();
  }

  @AfterAll
  static void stopWorker() {
    if (worker != null) {
      worker.close();
    }
  }

  private void startWorker() {
    if (worker == null || !worker.isAlive()) {
      worker = new OrchestratorProcess(core.getEnvironment()).awaitStart();
    }
  }

  private void awaitStatus(List<UUID> vms, String status) {
    startWorker();
    datacenter.awaitStatus(vms, status, PATIENCE, worker::log);
  }

  /** Reads the cluster as the orchestrator does every minute. */
  private void readCluster() {
    db.update("UPDATE nodes SET last_seen_at = NULL WHERE provider_id = ?", datacenter.providerId);
    new ProviderUsageRefresher(
            core.getBean(ProviderRepository.class),
            core.getBean(NodeRepository.class),
            core.getBean(NodeClusterRepository.class),
            store,
            core.getBean(VmMoves.class),
            core.getBean(PlatformTransactionManager.class),
            ExclusiveWork.withinProcess(),
            20)
        .refreshAll();
    Waiting.until(
        "the nodes to be read",
        Duration.ofSeconds(20),
        () ->
            db.queryForObject(
                    "SELECT count(*) FROM nodes WHERE provider_id = ? AND cpu_flags IS NOT NULL"
                        + " AND last_seen_at IS NOT NULL",
                    Integer.class,
                    datacenter.providerId)
                == 3,
        () -> db.queryForList("SELECT * FROM nodes").toString());
  }

  private UUID node(String name) {
    return db.queryForObject(
        "SELECT id FROM nodes WHERE provider_id = ? AND name = ?",
        UUID.class,
        datacenter.providerId,
        name);
  }

  private String nodeOf(UUID vm) {
    return db.queryForObject(
        "SELECT n.name FROM vms v JOIN nodes n ON n.id = v.node_id WHERE v.id = ?",
        String.class,
        vm);
  }

  private UUID vmIn(UUID group, String name) {
    UUID vm = datacenter.storeVm(name);
    db.update("UPDATE vms SET placement_group_id = ? WHERE id = ?", group, vm);
    return vm;
  }

  private UUID cpuType(String name, String flags, boolean isDefault) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO cpu_types (id, datacenter_id, name, model, flags, is_default)"
            + " VALUES (?, ?, ?, 'x86-64-v4', ?::text[], ?)",
        id,
        datacenter.datacenterId,
        name,
        flags,
        isDefault);
    return id;
  }

  private DeviceNeed gpuType() {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO device_types (id, datacenter_id, name, source) VALUES (?, ?, 'gpu', 'l40s')",
        id,
        datacenter.datacenterId);
    return new DeviceNeed(id, "gpu", List.of("l40s"), 1);
  }

  private void create(UUID vm) {
    datacenter.send("VM_CREATE_COMMAND", vm);
  }

  @Test
  void aRequiredGroupKeepsVmsOnDifferentNodes() {
    UUID group =
        store.createGroup(datacenter.grantId, null, "db", GroupRule.Kind.APART, Strength.REQUIRED);
    List<UUID> vms = IntStream.range(0, 3).mapToObj(i -> vmIn(group, "db-" + i)).toList();
    placement.check(datacenter.grantId, vms, true);
    vms.forEach(this::create);
    awaitStatus(vms, "ACTIVE");

    assertEquals(
        Set.of("pve1", "pve2", "pve3"), new HashSet<>(vms.stream().map(this::nodeOf).toList()));
    VmPlacementGroup shown = placement.groupsOf(vms).get(vms.getFirst());
    assertEquals("db", shown.getName());
    assertEquals(VmPlacementGroup.StateEnum.MET, shown.getState());

    // The API refuses the fourth, and so does the worker if it gets that far.
    UUID fourth = vmIn(group, "db-3");
    NoNodeFitsException refused =
        assertThrows(
            NoNodeFitsException.class,
            () -> placement.check(datacenter.grantId, List.of(fourth), true));
    assertTrue(refused.refusal().textForTenant().contains("\"db\""));
    create(fourth);
    awaitStatus(List.of(fourth), "ERROR");
    assertEquals(4 - 1, proxmox.vmNames().size());

    // An administrator of Proxmox moves one of them.
    proxmox.move(
        db.queryForObject("SELECT external_id FROM vms WHERE id = ?", String.class, vms.getFirst()),
        nodeOf(vms.get(1)));
    readCluster();
    assertEquals(nodeOf(vms.get(1)), nodeOf(vms.getFirst()));
    assertEquals(GroupState.NOT_MET, store.groups(List.of(group)).getFirst().state());
  }

  @Test
  void devicesAndCpuTypesDecideTheNodeAndReachProxmox() {
    readCluster();
    DeviceNeed gpu = gpuType();
    UUID v4 = cpuType("x86-64-v4", "{fpu,avx512f}", false);
    UUID rendering = datacenter.storeVm("rendering");
    store.addDevices(rendering, List.of(gpu));
    UUID modern = datacenter.storeVm("modern");
    db.update("UPDATE vms SET cpu_type_id = ? WHERE id = ?", v4, modern);
    placement.check(datacenter.grantId, List.of(rendering, modern), true);
    create(rendering);
    create(modern);
    awaitStatus(List.of(rendering, modern), "ACTIVE");

    assertEquals("pve2", nodeOf(rendering));
    Map<String, String> options = proxmox.createdWith("rendering");
    assertEquals("mapping=l40s,pcie=1", options.get("hostpci0"));
    assertEquals("q35", options.get("machine"));
    assertEquals("pve3", nodeOf(modern));
    assertEquals("x86-64-v4", proxmox.createdWith("modern").get("cpu"));

    // The only device is in use, also after the next reading.
    readCluster();
    UUID second = datacenter.storeVm("second");
    store.addDevices(second, List.of(gpu));
    NoNodeFitsException refused =
        assertThrows(
            NoNodeFitsException.class,
            () -> placement.check(datacenter.grantId, List.of(second), true));
    assertTrue(refused.refusal().textForTenant().contains("\"gpu\""));
    db.update("UPDATE vms SET status = 'DELETED' WHERE id = ?", rendering);
    placement.check(datacenter.grantId, List.of(second), true);
  }

  @Test
  void twoWorkersGiveOneDeviceToOneVm() {
    readCluster();
    DeviceNeed gpu = gpuType();
    List<UUID> vms = List.of(datacenter.storeVm("render-1"), datacenter.storeVm("render-2"));
    vms.forEach(vm -> store.addDevices(vm, List.of(gpu)));
    startWorker();
    try (var other = new OrchestratorProcess(core.getEnvironment()).awaitStart()) {
      vms.forEach(this::create);
      Waiting.until(
          "one VM to get the device and the other to fail",
          PATIENCE,
          () -> statusesOf(vms).equals(Set.of("ACTIVE", "ERROR")),
          () -> statusesOf(vms) + other.log());
    }
    assertEquals(1, proxmox.vmNames().size());

    // The one that failed holds nothing. The one that runs keeps its device while it is stopped.
    UUID active =
        db.queryForObject(
            "SELECT id FROM vms WHERE status = 'ACTIVE' AND id IN (?, ?)",
            UUID.class,
            vms.toArray());
    UUID next = datacenter.storeVm("render-3");
    store.addDevices(next, List.of(gpu));
    db.update("UPDATE vms SET status = 'STOPPED' WHERE id = ?", active);
    assertThrows(
        NoNodeFitsException.class, () -> placement.check(datacenter.grantId, List.of(next), true));
    db.update("UPDATE vms SET status = 'DELETED' WHERE id = ?", active);
    placement.check(datacenter.grantId, List.of(next), true);

    // Somebody removes the mapping in Proxmox.
    proxmox.unmapPciDevices("l40s");
    readCluster();
    assertThrows(
        NoNodeFitsException.class, () -> placement.check(datacenter.grantId, List.of(next), true));
  }

  private Set<String> statusesOf(List<UUID> vms) {
    return new HashSet<>(
        db.queryForList(
            "SELECT status::text FROM vms WHERE id IN (?, ?)", String.class, vms.toArray()));
  }

  @Test
  void policiesOfThePlatformDecideByOperatingSystem() {
    UUID hosts = UUID.randomUUID();
    db.update(
        "INSERT INTO host_groups (id, datacenter_id, name) VALUES (?, ?, 'windows')",
        hosts,
        datacenter.datacenterId);
    db.update(
        "INSERT INTO host_group_nodes (host_group_id, node_id) VALUES (?, ?)", hosts, node("pve3"));
    db.update(
        "INSERT INTO placement_policies (datacenter_id, name, host_group_id, effect, strength,"
            + " exclusive, os_types)"
            + " VALUES (?, 'licences', ?, 'RUN_ON', 'REQUIRED', true, '{windows}')",
        datacenter.datacenterId,
        hosts);
    UUID windows = datacenter.storeVm("ad");
    db.update(
        "UPDATE vms SET spec = spec || '{\"os\":{\"type\":\"windows\"}}' WHERE id = ?", windows);
    List<UUID> linux = IntStream.range(0, 4).mapToObj(i -> datacenter.storeVm("web-" + i)).toList();
    linux.forEach(
        vm ->
            db.update(
                "UPDATE vms SET spec = spec || '{\"os\":{\"type\":\"linux\"}}' WHERE id = ?", vm));
    create(windows);
    linux.forEach(this::create);
    awaitStatus(List.of(windows), "ACTIVE");
    awaitStatus(linux, "ACTIVE");

    assertEquals("pve3", nodeOf(windows));
    assertFalse(linux.stream().map(this::nodeOf).anyMatch("pve3"::equals));
    PolicyRule policy = store.policiesOf(datacenter.datacenterId).getFirst();
    assertEquals(Set.of(node("pve3")), policy.nodes());
    assertEquals(5, store.settledVms(datacenter.datacenterId).size());
    assertTrue(
        store.settledVms(datacenter.datacenterId).stream()
            .noneMatch(vm -> policy.isViolatedBy(vm.traits(), vm.nodeId(), List.of(policy))));
  }

  @Test
  void theDefaultStorageClassDecidesWhereProxmoxPutsTheDisk() {
    String storageClass = "shared-" + UUID.randomUUID();
    db.update(
        "INSERT INTO storage_classes (name, type, tier, features, capabilities, constraints)"
            + " VALUES (?, 'block', 'standard', '{}', '{}', '{}')",
        storageClass);
    db.update(
        "INSERT INTO storage_overrides (storage_class_name, provider_type, provider_storage_names)"
            + " VALUES (?, 'proxmox', '{local}')",
        storageClass);
    UUID before = newVm("before");
    core.getBean(DatacentersService.class)
        .updateDatacenterSettings(
            datacenter.datacenterId, new DatacenterSettings().defaultStorageClass(storageClass));
    UUID after = newVm("after");
    create(before);
    create(after);
    awaitStatus(List.of(before, after), "ACTIVE");

    assertTrue(proxmox.createdWith("before").get("scsi0").startsWith("local-lvm:"));
    assertTrue(proxmox.createdWith("after").get("scsi0").startsWith("local:"));
  }

  /** As the API saves it, without an orchestrator to call. */
  private UUID newVm(String name) {
    VmCreateRequest request =
        new VmCreateRequest()
            .name(name)
            .tenantDatacenterGrantId(datacenter.grantId)
            .spec(
                new VmSpec()
                    .compute(new ComputeSpec().cpus(1).memorySizeMb(512))
                    .storage(new StorageSpec().addDisksItem(new DiskSpec().sizeMb(1024))));
    return new TransactionTemplate(core.getBean(PlatformTransactionManager.class))
        .execute(
            status ->
                core.getBean(VmsService.class)
                    .saveVms(datacenter.tenantId, datacenter.grantId, List.of(request))
                    .getFirst()
                    .entity()
                    .getId());
  }

  @Test
  void theReadingCountsWhatMuxonDoesNotManage() {
    proxmox.addForeignVm(900, "pve1", "nas");
    readCluster();

    Map<String, Object> row = db.queryForMap("SELECT * FROM nodes WHERE id = ?", node("pve1"));
    assertEquals(1, row.get("other_guests"));
    assertEquals(512L, row.get("other_memory_mb"));
    assertEquals("AMD", row.get("cpu_vendor"));
    assertEquals(
        List.of("local", "local-lvm"), store.nodes(List.of(node("pve1"))).getFirst().storages());
    assertEquals(
        List.of("0000:41:00.0"),
        store.nodes(List.of(node("pve2"))).getFirst().devices().getFirst().addresses());
  }

  @Test
  void aVmGetsTheDefaultCpuTypeOfItsDatacenter() {
    UUID v4 = cpuType("x86-64-v4", "{avx512f}", true);
    VmSpec spec = new VmSpec().compute(new ComputeSpec().cpus(1));
    VmEntity vm = new VmEntity();

    placement.prepare(
        datacenter.tenantId, datacenter.grantId, datacenter.datacenterId, null, spec, vm);

    assertEquals(v4, vm.getCpuTypeId());
    assertEquals("x86-64-v4", spec.getCompute().getCpuType());
  }

  @Test
  void coreAloneRefusesDevices() {
    gpuType();
    VmSpec spec =
        new VmSpec().compute(new ComputeSpec()).devices(List.of(new DeviceRequest().type("gpu")));

    assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () ->
            placement.prepare(
                datacenter.tenantId,
                datacenter.grantId,
                datacenter.datacenterId,
                null,
                spec,
                new VmEntity()));
  }

  @Test
  void theGroupsOfAStackGoWithIt() {
    UUID stack = UUID.randomUUID();
    db.update(
        "INSERT INTO stack (id, tenant_datacenter_grant_id, name) VALUES (?, ?, 'shop')",
        stack,
        datacenter.grantId);
    UUID group =
        store.createGroup(
            datacenter.grantId, stack, "shop-db", GroupRule.Kind.APART, Strength.PREFERRED);
    UUID vm = vmIn(group, "db");
    assertTrue(store.hasGroupNamed(datacenter.grantId, "shop-db"));

    db.update("DELETE FROM stack WHERE id = ?", stack);

    assertFalse(store.isGroupOf(group, datacenter.grantId));
    assertNull(
        db.queryForObject("SELECT placement_group_id FROM vms WHERE id = ?", UUID.class, vm));
  }
}
