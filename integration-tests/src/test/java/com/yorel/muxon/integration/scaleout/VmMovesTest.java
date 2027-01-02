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
import com.yorel.muxon.api.model.DeviceKind;
import com.yorel.muxon.api.model.DeviceTypeRequest;
import com.yorel.muxon.api.model.MoveReadinessState;
import com.yorel.muxon.api.model.NoncompliantVm;
import com.yorel.muxon.api.model.NoncompliantVm.CauseEnum;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmDeviceAddRequest;
import com.yorel.muxon.api.model.VmMoveCreateRequest;
import com.yorel.muxon.api.model.VmMoveCreateRequest.WhenEnum;
import com.yorel.muxon.api.model.VmMoveInfo;
import com.yorel.muxon.api.model.VmMoveReadiness;
import com.yorel.muxon.api.model.VmMoveState;
import com.yorel.muxon.api.model.VmMoveTargets;
import com.yorel.muxon.api.model.VmUpdateRequest;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.VmHardwareService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.alerts.AlertConditionSource;
import com.yorel.muxon.services.alerts.AlertRule;
import com.yorel.muxon.services.compliance.PlacementCompliance;
import com.yorel.muxon.services.moves.VmMoveJobs;
import com.yorel.muxon.services.moves.VmMoveService;
import com.yorel.muxon.services.placement.DeviceTypeService;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.usage.ProviderUsageRefresher;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

/** Moves of VMs, from the service behind the API to a simulated Proxmox cluster. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VmMovesTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofSeconds(60);
  private static final Duration LONG = Duration.ofMinutes(5);
  private static final int ORCHESTRATOR_PORT = freePort();

  private static int freePort() {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @DynamicPropertySource
  static void orchestrator(DynamicPropertyRegistry registry) {
    registry.add(
        "spring.grpc.client.channels.orchestrator.address",
        () -> "static://127.0.0.1:" + ORCHESTRATOR_PORT);
  }

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private PlacementStore store;
  @Autowired private VmMoveService moves;
  @Autowired private VmMoveJobs moveJobs;
  @Autowired private PlacementCompliance compliance;
  @Autowired private List<AlertConditionSource> alerts;
  @Autowired private VmsService vms;
  @Autowired private VmPlacement placement;
  @Autowired private DeviceTypeService types;
  @Autowired private VmHardwareService hardware;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofMillis(200));
  private SimulatedDatacenter datacenter;
  private static OrchestratorProcess worker;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    datacenter = new SimulatedDatacenter(core, proxmox);
    startWorker();
  }

  private void startWorker() {
    if (worker == null || !worker.isAlive()) {
      worker =
          new OrchestratorProcess(
                  core.getEnvironment(),
                  "spring.grpc.server.port=" + ORCHESTRATOR_PORT,
                  "muxon.marks.interval-ms=1000")
              .awaitStart();
    }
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

  // ── Helpers ───────────────────────────────────────────────────────────────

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

  private String externalId(UUID vm) {
    return db.queryForObject("SELECT external_id FROM vms WHERE id = ?", String.class, vm);
  }

  /** A running VM on this node. */
  private UUID runningVm(String name, String node) {
    UUID vm = datacenter.requestVm(name);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);
    proxmox.move(externalId(vm), node);
    db.update("UPDATE vms SET node_id = ? WHERE id = ?", node(node), vm);
    return vm;
  }

  private VmMoveInfo move(UUID vm, String target, WhenEnum when) {
    return moves.move(
        datacenter.datacenterId,
        new VmMoveCreateRequest()
            .vmId(vm)
            .targetNodeId(target == null ? null : node(target))
            .when(when));
  }

  private VmMoveInfo find(VmMoveInfo move) {
    return moves.list(datacenter.datacenterId).stream()
        .filter(one -> one.getId().equals(move.getId()))
        .findFirst()
        .orElseThrow();
  }

  private VmMoveInfo await(VmMoveInfo move, VmMoveState state) {
    Waiting.until(
        "the move to be " + state,
        PATIENCE,
        () -> {
          datacenter.status(move.getVmId());
          return find(move).getState() == state;
        },
        () -> find(move) + "\n" + worker.log());
    return find(move);
  }

  private void awaitProgress(VmMoveInfo move) {
    Waiting.until(
        "the move to make progress",
        PATIENCE,
        () -> Integer.valueOf(50).equals(find(move).getProgressPercentage()),
        () -> find(move) + "\n" + worker.log());
  }

  private void awaitJobsDone(UUID vm) {
    Waiting.until(
        "the jobs to end",
        PATIENCE,
        () -> {
          datacenter.status(vm);
          return db.queryForObject(
                  "SELECT count(*) FROM jobs WHERE target_entity_id = ?"
                      + " AND status::text IN ('PENDING', 'RUNNING')",
                  Integer.class,
                  vm)
              == 0;
        },
        worker::log);
    datacenter.status(vm);
  }

  // ── Moving ────────────────────────────────────────────────────────────────

  @Test
  void aRunningVmMovesToTheChosenServerAndKeepsRunning() {
    UUID vm = runningVm("web", "pve1");

    VmMoveTargets targets = moves.targets(datacenter.datacenterId, vm);
    assertEquals(MoveReadinessState.NOW, targets.getState());
    assertEquals(1024L * 1024 * 1024, targets.getLocalDiskBytes());
    assertEquals("pve1", targets.getCurrentNode().getName());
    assertEquals(2, targets.getTargets().size());

    VmMoveInfo move = move(vm, "pve3", WhenEnum.NOW);
    assertEquals(VmMoveState.RUNNING, move.getState());
    assertEquals("pve1", move.getFromNode().getName());
    assertEquals("pve3", move.getToNode().getName());
    VmMoveInfo done = await(move, VmMoveState.DONE);

    assertNull(done.getError());
    assertEquals("pve3", nodeOf(vm));
    assertEquals("pve3", proxmox.nodeOf(externalId(vm)));
    assertTrue(proxmox.isRunning(externalId(vm)));
    assertEquals("ACTIVE", datacenter.status(vm));
    Map<String, String> asked = proxmox.moves().getFirst();
    assertEquals("1", asked.get("online"));
    assertEquals("1", asked.get("with-local-disks"));
    awaitJobsDone(vm);
    assertEquals(
        "COMPLETED",
        db.queryForObject(
            "SELECT status::text FROM jobs WHERE id = ?", String.class, done.getJobId()));
    assertEquals(Set.of(), proxmox.unknownRequests());
  }

  @Test
  void aStoppedVmStaysStopped() {
    UUID vm = runningVm("web", "pve1");
    vms.stopVm(datacenter.tenantId, vm);
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker::log);
    awaitJobsDone(vm);

    await(move(vm, null, WhenEnum.NOW), VmMoveState.DONE);

    assertEquals("STOPPED", datacenter.status(vm));
    assertFalse(proxmox.isRunning(externalId(vm)));
    assertFalse("pve1".equals(nodeOf(vm)));
  }

  @Test
  void aFailedMoveLeavesTheVmRunningOnItsServer() {
    UUID vm = runningVm("web", "pve1");
    proxmox.letMoves(Duration.ofMillis(200), "storage 'local-lvm' is full");

    VmMoveInfo failed = await(move(vm, "pve2", WhenEnum.NOW), VmMoveState.FAILED);

    assertTrue(failed.getError().contains("is full"), failed.getError());
    assertEquals("pve1", nodeOf(vm));
    assertEquals("ACTIVE", datacenter.status(vm));
    assertTrue(proxmox.isRunning(externalId(vm)));

    // It can be tried again.
    proxmox.letMoves(Duration.ofMillis(200), null);
    awaitJobsDone(vm);
    await(move(vm, "pve2", WhenEnum.NOW), VmMoveState.DONE);
  }

  @Test
  void aGroupThatKeepsVmsApartIsRespected() {
    UUID group =
        store.createGroup(datacenter.grantId, null, "db", GroupRule.Kind.APART, Strength.REQUIRED);
    UUID one = runningVm("db-1", "pve1");
    UUID other = runningVm("db-2", "pve2");
    db.update("UPDATE vms SET placement_group_id = ? WHERE id IN (?, ?)", group, one, other);

    NoNodeFitsException refused =
        assertThrows(NoNodeFitsException.class, () -> move(one, "pve2", WhenEnum.NOW));
    assertTrue(refused.refusal().textForAdministrator().contains("db"));
    assertEquals(List.of(), moves.list(datacenter.datacenterId));

    await(move(one, null, WhenEnum.NOW), VmMoveState.DONE);
    assertEquals("pve3", nodeOf(one));
  }

  @Test
  void aMoveAndANewVmDoNotTakeTheSamePlace() {
    UUID group =
        store.createGroup(datacenter.grantId, null, "db", GroupRule.Kind.APART, Strength.REQUIRED);
    UUID vm = runningVm("db-1", "pve1");
    UUID next = datacenter.storeVm("db-2");
    db.update("UPDATE vms SET placement_group_id = ? WHERE id IN (?, ?)", group, vm, next);
    db.update("UPDATE nodes SET status = 'DOWN' WHERE id = ?", node("pve3"));
    placement.check(datacenter.grantId, List.of(next), true);
    proxmox.letMoves(LONG, null);
    VmMoveInfo move = move(vm, null, WhenEnum.NOW);
    assertEquals("pve2", move.getToNode().getName());

    assertThrows(
        NoNodeFitsException.class, () -> placement.check(datacenter.grantId, List.of(next), true));

    awaitProgress(move);
    moves.cancel(datacenter.datacenterId, move.getId());
    await(move, VmMoveState.CANCELLED);
    assertEquals("pve1", nodeOf(vm));
    placement.check(datacenter.grantId, List.of(next), true);
  }

  @Test
  void aMoveRespectsTheCapacityOfServersAndTakesRoomOnBoth() {
    UUID vm = runningVm("web", "pve1");
    db.update(
        "UPDATE vms SET spec = jsonb_set(spec, '{compute,memorySizeMb}', '1024') WHERE id = ?", vm);
    UUID next = datacenter.storeVm("next");
    db.update("UPDATE vms SET spec = (SELECT spec FROM vms WHERE id = ?) WHERE id = ?", vm, next);
    db.update(
        "UPDATE datacenters SET memory_ratio = 1.0, host_memory_mb = 1024 WHERE id = ?",
        datacenter.datacenterId);
    db.update("UPDATE nodes SET mem_mb = 2560 WHERE provider_id = ?", datacenter.providerId);
    // It has room for the VM, but not with what is kept for the server itself.
    db.update("UPDATE nodes SET mem_mb = 2000 WHERE id = ?", node("pve3"));
    placement.check(datacenter.grantId, List.of(next), true);

    NoNodeFitsException refused =
        assertThrows(NoNodeFitsException.class, () -> move(vm, "pve3", WhenEnum.NOW));
    assertTrue(refused.refusal().textForAdministrator().contains("memory"));
    proxmox.letMoves(LONG, null);
    VmMoveInfo move = move(vm, null, WhenEnum.NOW);
    assertEquals("pve2", move.getToNode().getName());

    assertThrows(
        NoNodeFitsException.class, () -> placement.check(datacenter.grantId, List.of(next), true));

    awaitProgress(move);
    moves.cancel(datacenter.datacenterId, move.getId());
    await(move, VmMoveState.CANCELLED);
    placement.check(datacenter.grantId, List.of(next), true);
  }

  @Test
  void movesInOppositeDirectionsBothEnd() {
    UUID one = runningVm("one", "pve1");
    UUID other = runningVm("other", "pve2");

    VmMoveInfo there = move(one, "pve2", WhenEnum.NOW);
    VmMoveInfo back = move(other, "pve1", WhenEnum.NOW);

    await(there, VmMoveState.DONE);
    await(back, VmMoveState.DONE);
    assertEquals("pve2", nodeOf(one));
    assertEquals("pve1", nodeOf(other));
  }

  @Test
  void whatTheHypervisorRefusesDoesNotStart() {
    UUID vm = runningVm("web", "pve1");
    proxmox.attachLocalIso(externalId(vm));

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> move(vm, null, WhenEnum.NOW));

    assertTrue(refused.getMessage().contains("Detach it first"), refused.getMessage());
    assertEquals(List.of(), proxmox.moves());
  }

  // ── Actions during a move ─────────────────────────────────────────────────

  @Test
  void aStopCancelsTheMoveAndIsCarriedOut() {
    UUID vm = runningVm("web", "pve1");
    proxmox.letMoves(LONG, null);
    VmMoveInfo move = move(vm, "pve2", WhenEnum.NOW);
    awaitProgress(move);
    Vm shown = vms.getVm(datacenter.tenantId, vm);
    assertEquals("VM_MIGRATE", shown.getCurrentTask().getJobType());
    assertNull(shown.getNodeName());
    assertFalse(shown.getCurrentTask().getCurrentStep().contains("pve"));
    assertThrows(IllegalStateException.class, () -> vms.suspendVm(datacenter.tenantId, vm));

    vms.stopVm(datacenter.tenantId, vm);

    await(move, VmMoveState.CANCELLED);
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker::log);
    assertEquals("pve1", nodeOf(vm));
    assertFalse(proxmox.isRunning(externalId(vm)));
  }

  @Test
  void aVmIsDeletedInTheMiddleOfItsMove() {
    UUID vm = runningVm("web", "pve1");
    proxmox.letMoves(LONG, null);
    awaitProgress(move(vm, "pve2", WhenEnum.NOW));

    vms.deleteVm(datacenter.tenantId, vm);

    datacenter.awaitStatus(List.of(vm), "DELETED", PATIENCE, worker::log);
    assertEquals(List.of(), proxmox.vmNames());
  }

  @Test
  void theNextWorkerWaitsForTheMoveThatTheDeadOneBegan() {
    UUID vm = runningVm("web", "pve1");
    proxmox.letMoves(Duration.ofSeconds(15), null);
    VmMoveInfo move = move(vm, "pve3", WhenEnum.NOW);
    awaitProgress(move);

    worker.kill();
    startWorker();

    await(move, VmMoveState.DONE);
    assertEquals("pve3", nodeOf(vm));
    assertEquals(1, proxmox.moves().size());
  }

  // ── VMs that must not be moved while they run ─────────────────────────────

  @Test
  void aMarkedVmMovesWhenItIsStoppedAndStartsOnItsNewServer() {
    UUID vm = runningVm("db", "pve1");
    vms.patchVm(datacenter.tenantId, vm, new VmUpdateRequest().moveWhileRunning(false));
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> move(vm, "pve2", WhenEnum.NOW));
    assertTrue(refused.getMessage().contains("when it is next stopped"), refused.getMessage());

    VmMoveInfo move = move(vm, "pve2", WhenEnum.WHEN_STOPPED);
    assertEquals(VmMoveState.WAITING, move.getState());
    assertTrue(vms.getVm(datacenter.tenantId, vm).getMoveWaiting());

    vms.restartVm(datacenter.tenantId, vm);
    awaitJobsDone(vm);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);
    assertEquals(VmMoveState.WAITING, find(move).getState());

    proxmox.letMoves(Duration.ofSeconds(3), null);
    vms.stopVm(datacenter.tenantId, vm);
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker::log);
    vms.startVm(datacenter.tenantId, vm);

    await(move, VmMoveState.DONE);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);
    assertEquals("pve2", nodeOf(vm));
    assertEquals("pve2", proxmox.nodeOf(externalId(vm)));
    assertTrue(proxmox.isRunning(externalId(vm)));
    assertFalse(proxmox.moves().getFirst().containsKey("online"));
  }

  /** Reads the cluster as the orchestrator does every minute. */
  private void readCluster() {
    db.update(
        "UPDATE nodes SET last_seen_at = NULL, devices = NULL WHERE provider_id = ?",
        datacenter.providerId);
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

  @Test
  void aVmWithAUsbDeviceMovesStoppedToAServerWithTheSameMapping() {
    proxmox.mapUsbDevice("dongle-a", "pve1", "1-2");
    proxmox.mapUsbDevice("dongle-a", "pve2", "1-5");
    proxmox.mapUsbDevice("dongle-b", "pve3", "1-2");
    readCluster();
    types.create(
        datacenter.datacenterId,
        new DeviceTypeRequest()
            .name("dongle")
            .kind(DeviceKind.USB)
            .sources(List.of("dongle-a", "dongle-b")));
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = '{\"devices\": {\"dongle\": 5}}' WHERE id = ?",
        datacenter.grantId);
    UUID vm = runningVm("cad", "pve1");
    VmDeviceAddRequest dongle = new VmDeviceAddRequest().type("dongle");
    hardware.addDevice(datacenter.tenantId, vm, dongle);
    awaitJobsDone(vm);

    IllegalStateException running =
        assertThrows(IllegalStateException.class, () -> move(vm, "pve2", WhenEnum.NOW));
    assertTrue(running.getMessage().contains("(dongle)"), running.getMessage());
    vms.stopVm(datacenter.tenantId, vm);
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker::log);
    awaitJobsDone(vm);

    // The third server has the type too, but under a name that the VM's configuration lacks.
    Map<String, List<String>> against =
        moves.targets(datacenter.datacenterId, vm).getTargets().stream()
            .collect(
                Collectors.toMap(
                    target -> target.getNode().getName(), target -> target.getReasons()));
    assertEquals(List.of(), against.get("pve2"));
    assertTrue(
        against.get("pve3").stream().anyMatch(reason -> reason.contains("type dongle")),
        against.toString());

    proxmox.letMoves(Duration.ofSeconds(3), null);
    VmMoveInfo move = move(vm, "pve2", WhenEnum.NOW);
    assertThrows(
        IllegalStateException.class, () -> hardware.addDevice(datacenter.tenantId, vm, dongle));
    assertThrows(
        IllegalStateException.class, () -> hardware.removeDevice(datacenter.tenantId, vm, 0));
    await(move, VmMoveState.DONE);
    awaitJobsDone(vm);

    assertEquals("pve2", nodeOf(vm));
    assertEquals(Map.of("usb0", "mapping=dongle-a"), proxmox.devicesOf(externalId(vm)));
    assertEquals(
        List.of("usb:dongle-a"),
        db.queryForList("SELECT source FROM vm_devices WHERE vm_id = ?", String.class, vm));
    vms.startVm(datacenter.tenantId, vm);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);

    // The one on the second server is taken now, and the one on the first is free again.
    UUID there = runningVm("there", "pve2");
    assertThrows(
        NoNodeFitsException.class, () -> hardware.addDevice(datacenter.tenantId, there, dongle));
    UUID here = runningVm("here", "pve1");
    hardware.addDevice(datacenter.tenantId, here, dongle);
    awaitJobsDone(here);
    assertEquals(Map.of("usb0", "mapping=dongle-a"), proxmox.devicesOf(externalId(here)));
  }

  // ── VMs that break a rule ─────────────────────────────────────────────────

  private List<NoncompliantVm> broken() {
    return compliance.list(datacenter.datacenterId, true).getItems();
  }

  private long alertsAbout(UUID vm, Instant at) {
    return alerts.stream()
        .flatMap(source -> source.current(at).stream())
        .filter(alert -> alert.rule() == AlertRule.PLACEMENT_RULE_BROKEN)
        .filter(alert -> vm.equals(alert.resourceId()))
        .count();
  }

  private UUID group(GroupRule.Kind kind, UUID... members) {
    UUID group = store.createGroup(datacenter.grantId, null, "db", kind, Strength.REQUIRED);
    for (UUID vm : members) {
      db.update("UPDATE vms SET placement_group_id = ? WHERE id = ?", group, vm);
    }
    return group;
  }

  @Test
  void aVmThatSomebodyMovedInProxmoxIsListedAndMovedBack() {
    UUID one = runningVm("db-1", "pve1");
    UUID other = runningVm("db-2", "pve2");
    db.update(
        "UPDATE vms SET spec = jsonb_set(spec, '{compute,memorySizeMb}', '4096') WHERE id = ?",
        other);
    UUID group = group(GroupRule.Kind.APART, one, other);
    db.update(
        "UPDATE placement_groups SET updated_at = now() - interval '1 day' WHERE id = ?", group);
    assertEquals(List.of(), broken());

    proxmox.move(externalId(one), "pve2", "ann@pam");
    readCluster();

    assertEquals("pve2", nodeOf(one));
    NoncompliantVm found = broken().getFirst();
    assertEquals(1, broken().size());
    assertEquals(one, found.getVmId());
    assertEquals(CauseEnum.MOVED_OUTSIDE, found.getCause());
    // Proxmox is asked for the name after the move is stored.
    Waiting.until(
        "the name of who moved it",
        PATIENCE,
        () -> "ann@pam".equals(broken().getFirst().getOutsideMove().getRequestedBy()),
        () -> proxmox.unknownRequests() + worker.log());
    assertEquals("pve1", found.getOutsideMove().getFromNode().getName());
    assertEquals(MoveReadinessState.NOW, found.getFix().getState());
    // Noticing it again is not another move.
    readCluster();
    assertEquals(1, moves.list(datacenter.datacenterId).size());
    assertEquals(found.getSince(), broken().getFirst().getSince());

    assertEquals(0, alertsAbout(one, Instant.now()), "not at once");
    assertEquals(1, alertsAbout(one, Instant.now().plusSeconds(600)));

    VmMoveInfo fix = compliance.fix(datacenter.datacenterId, List.of(one)).getFirst().getMove();
    await(fix, VmMoveState.DONE);

    assertEquals(found.getFix().getTargetNode().getName(), nodeOf(one));
    assertFalse("pve2".equals(nodeOf(one)));
    assertEquals(List.of(), broken());
    assertEquals(
        0,
        db.queryForObject(
            "SELECT count(*) FROM placement_breaks WHERE vm_id = ?", Integer.class, one));
  }

  @Test
  void vmsThatJoinAGroupAreBroughtTogether() {
    UUID one = runningVm("app-1", "pve1");
    UUID two = runningVm("app-2", "pve1");
    UUID marked = runningVm("app-3", "pve3");
    vms.patchVm(datacenter.tenantId, marked, new VmUpdateRequest().moveWhileRunning(false));
    group(GroupRule.Kind.TOGETHER, one, two, marked);

    NoncompliantVm found = broken().getFirst();
    assertEquals(marked, found.getVmId());
    assertEquals(CauseEnum.GROUP_CHANGED, found.getCause());
    assertEquals(MoveReadinessState.WHEN_STOPPED, found.getFix().getState());
    assertEquals("pve1", found.getFix().getTargetNode().getName());

    VmMoveInfo fix = compliance.fix(datacenter.datacenterId, List.of(marked)).getFirst().getMove();
    assertEquals(VmMoveState.WAITING, fix.getState());
    assertEquals(fix.getId(), broken().getFirst().getOpenMove().getId());

    vms.stopVm(datacenter.tenantId, marked);
    await(fix, VmMoveState.DONE);
    assertEquals("pve1", nodeOf(marked));
    assertEquals(List.of(), broken());
  }

  @Test
  void aGroupWithMoreVmsThanServersSaysThatNothingHelps() {
    UUID[] members = {
      runningVm("db-1", "pve1"),
      runningVm("db-2", "pve2"),
      runningVm("db-3", "pve3"),
      runningVm("db-4", "pve3")
    };
    group(GroupRule.Kind.APART, members);

    List<NoncompliantVm> found = broken();

    assertEquals(1, found.size());
    assertEquals(MoveReadinessState.NEVER, found.getFirst().getFix().getState());
    var result =
        compliance
            .fix(datacenter.datacenterId, List.of(found.getFirst().getVmId(), members[0]))
            .stream()
            .toList();
    assertTrue(result.getFirst().getError().contains("db"), result.toString());
    assertEquals("The VM does not break a rule in this datacenter.", result.getLast().getError());
    assertEquals(List.of(), moves.list(datacenter.datacenterId));
  }

  @Test
  void proxmoxSaysThatMuxonManagesTheVm() {
    UUID vm = runningVm("web", "pve1");
    awaitMark(vm);
    String id = externalId(vm);
    assertEquals("muxon", proxmox.settingsOf(id).get("tags"));
    assertTrue(proxmox.settingsOf(id).get("description").startsWith("**Managed by Muxon.**"));

    // As a VM from before this existed, which has notes of others.
    proxmox.describe(id, "Ask Ann", "prod");
    db.update("UPDATE vms SET marked_at = NULL WHERE id = ?", vm);
    awaitMark(vm);
    assertEquals("prod;muxon", proxmox.settingsOf(id).get("tags"));
    assertTrue(proxmox.settingsOf(id).get("description").endsWith("\n\nAsk Ann"));
  }

  private void awaitMark(UUID vm) {
    Waiting.until(
        "the mark",
        PATIENCE,
        () ->
            Boolean.TRUE.equals(
                db.queryForObject(
                    "SELECT marked_at IS NOT NULL FROM vms WHERE id = ?", Boolean.class, vm)),
        worker::log);
  }

  @Test
  void aWaitingMoveThatNoLongerFitsFailsAndTheVmCanBeStarted() {
    UUID vm = runningVm("db", "pve1");
    VmMoveInfo move = move(vm, "pve2", WhenEnum.WHEN_STOPPED);
    db.update(
        "UPDATE nodes SET status = 'DOWN' WHERE provider_id = ? AND name <> 'pve1'",
        datacenter.providerId);

    vms.stopVm(datacenter.tenantId, vm);

    assertTrue(await(move, VmMoveState.FAILED).getError().startsWith("No server can run"));
    awaitJobsDone(vm);
    vms.startVm(datacenter.tenantId, vm);
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker::log);
    assertEquals("pve1", nodeOf(vm));
  }

  @Test
  void theSweepFindsWhatADeadProcessLeft() {
    UUID vm = runningVm("db", "pve1");
    VmMoveInfo move = move(vm, "pve2", WhenEnum.WHEN_STOPPED);
    // Stored without the event that starts the move.
    proxmox.onRequest(request -> {}, request -> {});
    db.update("UPDATE vms SET status = 'STOPPED', power_state = 'OFF' WHERE id = ?", vm);

    moveJobs.sweep();

    await(move, VmMoveState.DONE);

    // A move whose job was never created does not stay open.
    awaitJobsDone(vm);
    UUID lost = UUID.randomUUID();
    db.update(
        "INSERT INTO vm_moves (id, vm_id, datacenter_id, cause, state, started_at)"
            + " VALUES (?, ?, ?, 'ADMIN', 'RUNNING', now() - interval '1 hour')",
        lost,
        vm,
        datacenter.datacenterId);
    db.update(
        "UPDATE vm_moves SET ended_at = now() - interval '91 days' WHERE id = ?", move.getId());
    moveJobs.sweep();
    List<VmMoveInfo> left = moves.list(datacenter.datacenterId);
    assertEquals(List.of(lost), left.stream().map(VmMoveInfo::getId).toList());
    assertEquals(VmMoveState.FAILED, left.getFirst().getState());
  }

  @Test
  void saysForEveryVmOfAServerWhetherItCanMove() {
    UUID web = runningVm("web", "pve1");
    UUID db1 = runningVm("db", "pve1");
    UUID iso = runningVm("iso", "pve1");
    runningVm("elsewhere", "pve2");
    vms.patchVm(datacenter.tenantId, db1, new VmUpdateRequest().moveWhileRunning(false));
    proxmox.attachLocalIso(externalId(iso));

    Map<UUID, MoveReadinessState> found =
        moves.movable(datacenter.datacenterId, node("pve1")).stream()
            .collect(Collectors.toMap(VmMoveReadiness::getVmId, VmMoveReadiness::getState));

    assertEquals(
        Map.of(
            web, MoveReadinessState.NOW,
            db1, MoveReadinessState.WHEN_STOPPED,
            iso, MoveReadinessState.NEVER),
        found);
    assertEquals(3L, Stream.of(web, db1, iso).map(this::nodeOf).filter("pve1"::equals).count());
  }
}
