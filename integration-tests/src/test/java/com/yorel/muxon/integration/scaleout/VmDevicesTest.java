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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.DeviceKind;
import com.yorel.muxon.api.model.DeviceType;
import com.yorel.muxon.api.model.DeviceTypeRequest;
import com.yorel.muxon.api.model.VmDevice;
import com.yorel.muxon.api.model.VmDeviceAddRequest;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.grpc.workflow.v1.ChangeVMDeviceRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.VmHardwareService;
import com.yorel.muxon.services.placement.DeviceTypeService;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import com.yorel.muxon.worker.usage.ProviderUsageRefresher;
import io.grpc.ManagedChannel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.grpc.client.GrpcChannelFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

/** USB devices of VMs from Core over an orchestrator to a simulated Proxmox cluster. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VmDevicesTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofSeconds(60);

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private GrpcChannelFactory channels;
  @Autowired private PlacementStore store;
  @Autowired private VmPlacement placement;
  @Autowired private DeviceTypeService types;
  @Autowired private VmHardwareService hardware;

  /** Passes calls on to the orchestrator of this test. */
  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofMillis(300));
  private SimulatedDatacenter datacenter;
  private static OrchestratorProcess worker;
  private ManagedChannel channel;
  private DeviceType dongle;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    proxmox.mapUsbDevice("dongle-a", "pve2", "1-2");
    proxmox.mapUsbDevice("dongle-b", "pve2", "1-3");
    datacenter = new SimulatedDatacenter(core, proxmox);
    readCluster();
    dongle =
        types.create(
            datacenter.datacenterId,
            new DeviceTypeRequest()
                .name("dongle")
                .kind(DeviceKind.USB)
                .sources(List.of("dongle-a", "dongle-b")));
    limit(2);
    if (worker == null || !worker.isAlive()) {
      worker = new OrchestratorProcess(core.getEnvironment()).awaitStart();
    }
    channel = channels.createChannel("localhost:" + worker.port());
    var stub = VMWorkflowServiceGrpc.newBlockingStub(channel);
    when(workflow.changeDevice(any()))
        .thenAnswer(call -> stub.changeDevice(call.<ChangeVMDeviceRequest>getArgument(0)));
  }

  @AfterEach
  void stop() {
    if (channel != null) {
      channel.shutdownNow();
    }
    proxmox.close();
  }

  @AfterAll
  static void stopWorker() {
    if (worker != null) {
      worker.close();
    }
  }

  private void limit(int count) {
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = ?::jsonb WHERE id = ?",
        "{\"devices\": {\"dongle\": " + count + "}}",
        datacenter.grantId);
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
                    "SELECT count(*) FROM nodes WHERE provider_id = ? AND devices IS NOT NULL"
                        + " AND last_seen_at IS NOT NULL",
                    Integer.class,
                    datacenter.providerId)
                == 3,
        () -> db.queryForList("SELECT * FROM nodes").toString());
  }

  /** A VM that runs on the node with the USB devices. */
  private UUID runningVm(String name) {
    UUID vm = datacenter.requestVm(name);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);
    proxmox.move(externalId(vm), "pve2");
    db.update(
        "UPDATE vms SET node_id = (SELECT id FROM nodes WHERE provider_id = ? AND name = 'pve2')"
            + " WHERE id = ?",
        datacenter.providerId,
        vm);
    return vm;
  }

  private String externalId(UUID vm) {
    return db.queryForObject("SELECT external_id FROM vms WHERE id = ?", String.class, vm);
  }

  private UUID add(UUID vm) {
    return hardware
        .addDevice(datacenter.tenantId, vm, new VmDeviceAddRequest().type("dongle"))
        .getOperationId();
  }

  private void awaitJob(UUID job, String status) {
    Waiting.until(
        "the job to be " + status,
        PATIENCE,
        () -> {
          // The events settle what the VM has.
          datacenter.status(job);
          return status.equals(
              db.queryForObject("SELECT status::text FROM jobs WHERE id = ?", String.class, job));
        },
        () -> db.queryForList("SELECT * FROM jobs WHERE id = ?", job) + worker.log());
  }

  private void awaitDevices(UUID vm, List<Integer> slots) {
    Waiting.until(
        "the VM to have the devices " + slots,
        PATIENCE,
        () -> {
          datacenter.status(vm);
          List<VmDevice> now = devices(vm);
          return now.stream().allMatch(device -> device.getState() == null)
              && now.stream().map(VmDevice::getSlot).toList().equals(slots);
        },
        () -> devices(vm) + worker.log());
  }

  private List<VmDevice> devices(UUID vm) {
    return placement.devicesOf(List.of(vm)).getOrDefault(vm, List.of());
  }

  private int countInSpec(UUID vm) {
    return db.queryForObject(
        "SELECT COALESCE((spec #>> '{devices,0,count}')::int, 0) FROM vms WHERE id = ?",
        Integer.class,
        vm);
  }

  @Test
  void aRunningVmGetsAndGivesBackUsbDevices() {
    UUID cad = runningVm("cad");
    UUID other = runningVm("other");

    awaitJob(add(cad), "COMPLETED");
    awaitDevices(cad, List.of(0));
    assertEquals(Map.of("usb0", "mapping=dongle-a"), proxmox.devicesOf(externalId(cad)));
    assertEquals(1, countInSpec(cad));
    assertEquals("ACTIVE", datacenter.status(cad));

    awaitJob(add(other), "COMPLETED");
    awaitDevices(other, List.of(0));
    assertEquals(Map.of("usb0", "mapping=dongle-b"), proxmox.devicesOf(externalId(other)));

    // Both count toward the limit, and none is left after it is raised.
    assertThrows(QuotaExceededException.class, () -> add(cad));
    limit(5);
    NoNodeFitsException none = assertThrows(NoNodeFitsException.class, () -> add(cad));
    assertTrue(none.refusal().textForTenant().contains("\"dongle\""));
    assertEquals(1, devices(cad).size());
    readCluster();
    assertEquals(2, type().getNodes().getFirst().getUsed());

    UUID removal = hardware.removeDevice(datacenter.tenantId, other, 0).getOperationId();
    awaitJob(removal, "COMPLETED");
    awaitDevices(other, List.of());
    assertEquals(Map.of(), proxmox.devicesOf(externalId(other)));
    assertEquals(0, countInSpec(other));

    awaitJob(add(cad), "COMPLETED");
    awaitDevices(cad, List.of(0, 1));
    assertEquals(
        Map.of("usb0", "mapping=dongle-a", "usb1", "mapping=dongle-b"),
        proxmox.devicesOf(externalId(cad)));
    assertEquals(2, countInSpec(cad));
    assertEquals(
        4,
        db.queryForObject(
            "SELECT count(*) FROM audit_logs WHERE action LIKE 'vm:device_%' AND tenant_id = ?",
            Integer.class, datacenter.tenantId));
  }

  @Test
  void aVmWithAnUnpluggedDeviceDoesNotStartUntilItIsRemoved() {
    UUID cad = runningVm("cad");
    awaitJob(add(cad), "COMPLETED");
    awaitDevices(cad, List.of(0));
    datacenter.send("VM_STOP_COMMAND", cad);
    datacenter.awaitStatus(List.of(cad), "STOPPED", PATIENCE, worker::log);

    proxmox.unplugUsbDevice("dongle-a");
    readCluster();
    DeviceType shown = type();
    assertEquals("dongle-a", shown.getMissing().getFirst().getSource());
    assertEquals(cad, shown.getMissing().getFirst().getVm().getId());
    assertEquals(1, shown.getNodes().getFirst().getTotal());

    datacenter.send("VM_START_COMMAND", cad);
    Waiting.until(
        "the start to fail",
        PATIENCE,
        () ->
            db
                .queryForList(
                    "SELECT error_message FROM orchestrator_queue WHERE entity_id = ? AND"
                        + " queue_type = 'VM_START_COMMAND' AND status = 'FAILED'",
                    String.class,
                    cad)
                .stream()
                .anyMatch(message -> message.contains("USB devices (dongle)")),
        () -> db.queryForList("SELECT * FROM orchestrator_queue") + worker.log());
    assertEquals(1, devices(cad).size());

    awaitJob(hardware.removeDevice(datacenter.tenantId, cad, 0).getOperationId(), "COMPLETED");
    awaitDevices(cad, List.of());
    datacenter.send("VM_START_COMMAND", cad);
    datacenter.awaitStatus(List.of(cad), "ACTIVE", PATIENCE, worker::log);
  }

  @Test
  void aNewVmGetsAUsbDeviceWithoutTheEnterpriseEdition() {
    UUID vm = datacenter.storeVm("licensed");
    store.addDevices(vm, List.of(store.offeredDevices(datacenter.datacenterId).get("dongle")));
    datacenter.send("VM_CREATE_COMMAND", vm);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);

    assertEquals("mapping=dongle-a", proxmox.createdWith("licensed").get("usb0"));
    assertFalse(proxmox.createdWith("licensed").containsKey("machine"));
    assertEquals(
        "dongle-a",
        db.queryForObject("SELECT source FROM vm_devices WHERE vm_id = ?", String.class, vm)
            .substring("usb:".length()));
  }

  @Test
  void twoVmsThatAskForTheLastDeviceAtOnceDoNotBothGetIt() {
    List<UUID> vms = List.of(runningVm("one"), runningVm("two"));
    types.update(
        datacenter.datacenterId,
        dongle.getId(),
        new DeviceTypeRequest().name("dongle").source("dongle-b"));

    long got =
        vms.stream()
            .map(
                vm ->
                    CompletableFuture.supplyAsync(
                        () -> {
                          try {
                            return add(vm);
                          } catch (NoNodeFitsException e) {
                            return null;
                          }
                        }))
            .toList()
            .stream()
            .map(CompletableFuture::join)
            .flatMap(Stream::ofNullable)
            .count();

    assertEquals(1, got);
    assertEquals(1, devices(vms.get(0)).size() + devices(vms.get(1)).size());
  }

  @Test
  void whatAVmHasCannotBeTakenFromTheType() {
    UUID cad = runningVm("cad");
    awaitJob(add(cad), "COMPLETED");
    awaitDevices(cad, List.of(0));

    assertThrows(
        IllegalStateException.class,
        () ->
            types.update(
                datacenter.datacenterId,
                dongle.getId(),
                new DeviceTypeRequest().name("dongle").source("dongle-b")));
    types.update(
        datacenter.datacenterId,
        dongle.getId(),
        new DeviceTypeRequest().name("dongle").source("dongle-a"));
    assertThrows(
        IllegalStateException.class, () -> types.delete(datacenter.datacenterId, dongle.getId()));
    ResponseStatusException pci =
        assertThrows(
            ResponseStatusException.class,
            () ->
                types.create(
                    datacenter.datacenterId, new DeviceTypeRequest().name("gpu").source("l40s")));
    assertEquals(422, pci.getStatusCode().value());
  }

  private DeviceType type() {
    return types.list(datacenter.datacenterId).getFirst();
  }
}
