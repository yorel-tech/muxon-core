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
package com.yorel.muxon.services.moves;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.MoveReadinessState;
import com.yorel.muxon.api.model.VmMoveCreateRequest;
import com.yorel.muxon.api.model.VmMoveCreateRequest.WhenEnum;
import com.yorel.muxon.api.model.VmMoveInfo;
import com.yorel.muxon.api.model.VmMoveReadiness;
import com.yorel.muxon.api.model.VmMoveTargets;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.MoveRequest;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.VmTraits;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.services.AuditService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageImpl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class VmMoveServiceTest {

  private static final long GIB = 1024;

  private final UUID datacenterId = UUID.randomUUID();
  private final UUID moveId = UUID.randomUUID();
  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final NodeRepository nodes = mock(NodeRepository.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final HypervisorMoveChecks hypervisor = mock(HypervisorMoveChecks.class);
  private final PlacementStore store = mock(PlacementStore.class);
  private final VmPlacements placements = mock(VmPlacements.class);
  private final VmMoves moves = mock(VmMoves.class);
  private final VmMoveJobs moveJobs = mock(VmMoveJobs.class);
  private final AuditService audit = mock(AuditService.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final VmMoveService service =
      new VmMoveService(
          datacenters,
          grants,
          nodes,
          vms,
          jobs,
          mock(IdpUserRepository.class),
          hypervisor,
          store,
          placements,
          moves,
          moveJobs,
          audit,
          db);

  private final NodeClusterEntity cluster = new NodeClusterEntity();
  private final NodeEntity a = node("pve1");
  private final NodeEntity b = node("pve2");
  private final NodeEntity c = node("pve3");
  private final VmEntity vm = new VmEntity();

  private NodeEntity node(String name) {
    NodeEntity node = new NodeEntity(name);
    node.setId(UUID.randomUUID());
    node.setCluster(cluster);
    return node;
  }

  @BeforeEach
  void prepare() {
    cluster.setId(UUID.randomUUID());
    DatacenterEntity datacenter = new DatacenterEntity();
    datacenter.setId(datacenterId);
    datacenter.setNodeCluster(cluster);
    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(UUID.randomUUID());
    grant.setDatacenter(datacenter);
    vm.setId(UUID.randomUUID());
    vm.setName("web");
    vm.setExternalId("101");
    vm.setNodeId(a.getId());
    vm.setStatus(VmStatus.ACTIVE);
    vm.setTenantDatacenterGrantId(grant.getId());
    List<NodeEntity> all = List.of(a, b, c);
    when(datacenters.findByIdWithNodeClusterAndProvider(datacenterId))
        .thenReturn(Optional.of(datacenter));
    when(grants.findById(grant.getId())).thenReturn(Optional.of(grant));
    when(grants.findByDatacenter_Id(datacenterId)).thenReturn(List.of(grant));
    when(nodes.findByGrantId(grant.getId())).thenReturn(all);
    when(nodes.findByCluster_IdIn(List.of(cluster.getId()))).thenReturn(all);
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(placements.choose(any(), any()))
        .thenAnswer(call -> ((Supplier<?>) call.getArgument(1)).get());
    when(store.load(any(), any(), any()))
        .thenReturn(
            new ClusterState(
                List.of(state(a, 64), state(b, 32), state(c, 64)),
                List.of(),
                List.of(),
                Set.of(),
                false));
    when(store.moveRequest(any(), anyBoolean()))
        .thenAnswer(
            call ->
                Optional.of(
                    new MoveRequest(
                        new PlacementRequest(
                            call.getArgument(0),
                            "web",
                            1024,
                            1,
                            new VmTraits(null, UUID.randomUUID(), null, Set.of()),
                            null,
                            null,
                            List.of(),
                            Set.of()),
                        a.getId(),
                        null,
                        Map.of())));
    when(moves.add(any(), any(), any(), any(), any(), anyBoolean(), any(), any()))
        .thenReturn(moveId);
    when(db.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenReturn(List.of(new VmMoveInfo().id(moveId).vmId(vm.getId())));
    answers(vm, true, List.of(), List.of(), Map.of());
  }

  private com.yorel.muxon.api.model.ComplianceFix plan(UUID home, Integer brokenPreferences) {
    when(vms.findAllById(List.of(vm.getId()))).thenReturn(List.of(vm));
    when(moves.openOf(vm.getId())).thenReturn(Optional.empty());
    return service
        .plan(
            datacenterId,
            List.of(new VmMoveService.WantedMove(vm.getId(), home, brokenPreferences)))
        .get(vm.getId());
  }

  @Test
  void aPlanNamesTheServerAndHowTheVmGetsThere() {
    var now = plan(b.getId(), null);
    assertEquals(MoveReadinessState.NOW, now.getState());
    assertEquals("pve2", now.getTargetNode().getName());
    assertEquals(7 * GIB, now.getLocalDiskBytes());
    assertEquals("pve3", plan(null, null).getTargetNode().getName());

    vm.setMoveWhileRunning(false);
    assertEquals(MoveReadinessState.WHEN_STOPPED, plan(null, null).getState());
  }

  @Test
  void aPlanSaysWhyAVmCannotMove() {
    answers(vm, true, List.of("It has a snapshot."), List.of("It has a snapshot."), Map.of());
    var never = plan(null, null);
    assertEquals(MoveReadinessState.NEVER, never.getState());
    assertEquals(List.of("It has a snapshot."), never.getReasons());
    assertNull(never.getTargetNode());

    answers(vm, true, List.of(), List.of(), Map.of());
    assertEquals(MoveReadinessState.NEVER, plan(UUID.randomUUID(), null).getState());
    // No rule is broken on the others, so one broken preference is enough to move for.
    assertEquals(MoveReadinessState.NOW, plan(null, 1).getState());
    assertEquals(MoveReadinessState.NEVER, plan(null, 0).getState());
    verify(moves, never()).add(any(), any(), any(), any(), any(), anyBoolean(), any(), any());
  }

  private static NodeState state(NodeEntity node, int gib) {
    return new NodeState(
        node.getId(), node.getName(), true, gib * GIB, 8, null, null, null, null, 0, 0, 0);
  }

  private void answers(
      VmEntity of,
      boolean running,
      List<String> now,
      List<String> whenStopped,
      Map<UUID, List<String>> byNode) {
    when(hypervisor.ask(eq(datacenterId), any(), any()))
        .thenReturn(
            Map.of(of.getId(), new VmMoveCheck(running, now, whenStopped, byNode, 7 * GIB)));
  }

  private VmMoveCreateRequest wish(UUID target, WhenEnum when) {
    return new VmMoveCreateRequest().vmId(vm.getId()).targetNodeId(target).when(when);
  }

  private String refusedWith(VmMoveCreateRequest wish) {
    return assertThrows(IllegalStateException.class, () -> service.move(datacenterId, wish))
        .getMessage();
  }

  @Test
  void movesToTheBestServerAndHoldsAPlaceThere() {
    service.move(datacenterId, wish(null, WhenEnum.NOW));

    verify(moves)
        .add(vm.getId(), datacenterId, a.getId(), null, VmMove.Cause.ADMIN, false, 7 * GIB, null);
    ArgumentCaptor<PlacedVm> place = ArgumentCaptor.forClass(PlacedVm.class);
    verify(moves).reserve(eq(moveId), place.capture());
    assertEquals(c.getId(), place.getValue().nodeId());
    verify(moveJobs).dispatch(moveId, vm);
    verify(audit).logAction(eq("vm:move"), any(), any(), eq(vm.getId()), any());
  }

  @Test
  void aServerThatDoesNotFitIsRefusedWithItsReason() {
    answers(vm, true, List.of(), List.of(), Map.of(b.getId(), List.of("no storage fast")));

    NoNodeFitsException refused =
        assertThrows(
            NoNodeFitsException.class,
            () -> service.move(datacenterId, wish(b.getId(), WhenEnum.NOW)));

    assertTrue(refused.refusal().textForAdministrator().contains("no storage fast"));
    verify(moveJobs, never()).dispatch(any(), any());
  }

  @Test
  void whatTheHypervisorRefusesIsPassedOn() {
    answers(vm, true, List.of("Detach the ISO."), List.of("Detach the ISO."), Map.of());

    assertEquals("Detach the ISO.", refusedWith(wish(null, WhenEnum.NOW)));
    assertEquals("Detach the ISO.", refusedWith(wish(null, WhenEnum.WHEN_STOPPED)));
  }

  @Test
  void aMarkedVmWaitsOrIsRefused() {
    vm.setMoveWhileRunning(false);

    assertTrue(refusedWith(wish(null, WhenEnum.NOW)).contains("when it is next stopped"));
    service.move(datacenterId, wish(b.getId(), WhenEnum.WHEN_STOPPED));

    verify(moves).add(any(), any(), any(), eq(b.getId()), any(), eq(true), any(), any());
    verify(moves, never()).reserve(any(), any());
    verify(moveJobs, never()).dispatch(any(), any());
  }

  @Test
  void aMarkedVmThatIsStoppedMovesAtOnce() {
    vm.setMoveWhileRunning(false);
    vm.setStatus(VmStatus.STOPPED);
    answers(vm, false, List.of(), List.of(), Map.of());

    service.move(datacenterId, wish(null, WhenEnum.WHEN_STOPPED));

    verify(moveJobs).dispatch(moveId, vm);
  }

  @Test
  void theRefusalNamesTheDevice() {
    when(store.devicesOf(vm.getId()))
        .thenReturn(List.of(new AttachedDevice("RTX 4000", "gpu", null, 0)));

    assertTrue(refusedWith(wish(null, WhenEnum.NOW)).contains("RTX 4000"));
  }

  @Test
  void aSuspendedBusyOrMovingVmIsRefused() {
    vm.setStatus(VmStatus.SUSPENDED);
    assertTrue(refusedWith(wish(null, WhenEnum.NOW)).contains("suspended"));

    vm.setStatus(VmStatus.ACTIVE);
    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of(new JobEntity()));
    assertTrue(refusedWith(wish(null, WhenEnum.NOW)).contains("busy"));

    VmMove waiting = mock(VmMove.class);
    when(waiting.state()).thenReturn(VmMove.State.WAITING);
    when(moves.openOf(vm.getId())).thenReturn(Optional.of(waiting));
    assertTrue(refusedWith(wish(null, WhenEnum.NOW)).contains("Cancel that one first"));
    verify(hypervisor, never()).ask(any(), any(), any());
  }

  @Test
  void ofTwoRequestsAtOnceOneIsRefused() {
    when(moves.add(any(), any(), any(), any(), any(), anyBoolean(), any(), any()))
        .thenThrow(new DuplicateKeyException("uk_vm_moves_open"));

    assertTrue(refusedWith(wish(null, WhenEnum.NOW)).contains("already"));
  }

  @Test
  void aServerThatIsNotThereOrHasTheVmAlreadyIsRefused() {
    assertThrows(
        EntityNotFoundException.class,
        () -> service.move(datacenterId, wish(UUID.randomUUID(), WhenEnum.NOW)));
    assertTrue(refusedWith(wish(a.getId(), WhenEnum.NOW)).contains("already"));
    assertThrows(
        EntityNotFoundException.class,
        () -> service.move(UUID.randomUUID(), wish(null, WhenEnum.NOW)));
  }

  @Test
  void aMoveWithoutAJobEnds() {
    doThrow(new IllegalStateException("no orchestrator")).when(moveJobs).dispatch(any(), any());

    refusedWith(wish(null, WhenEnum.NOW));

    verify(moves).end(moveId, VmMove.State.FAILED, "The move did not begin: no orchestrator");
  }

  @Test
  void theTargetsHaveTheirReasonsAndTheBestOne() {
    answers(vm, true, List.of(), List.of(), Map.of(c.getId(), List.of("no bridge vmbr1")));

    VmMoveTargets targets = service.targets(datacenterId, vm.getId());

    assertEquals(MoveReadinessState.NOW, targets.getState());
    assertEquals(b.getId(), targets.getRecommendedNodeId());
    assertEquals("pve1", targets.getCurrentNode().getName());
    assertEquals(7 * GIB, targets.getLocalDiskBytes());
    assertEquals(
        List.of(List.of(), List.of("no bridge vmbr1")),
        targets.getTargets().stream().map(target -> target.getReasons()).toList());
  }

  @Test
  void aRunningMarkedVmIsJudgedAsIfItWasStopped() {
    vm.setMoveWhileRunning(false);

    VmMoveTargets targets = service.targets(datacenterId, vm.getId());

    assertEquals(MoveReadinessState.WHEN_STOPPED, targets.getState());
    assertEquals(1, targets.getReasons().size());
    verify(store).moveRequest(vm.getId(), false);
  }

  @Test
  void withNoServerLeftNoneIsRecommended() {
    answers(
        vm, true, List.of(), List.of(), Map.of(b.getId(), List.of("x"), c.getId(), List.of("y")));

    assertNull(service.targets(datacenterId, vm.getId()).getRecommendedNodeId());
  }

  @Test
  void saysForEachVmOfAServerWhetherItCanMove() {
    VmEntity marked = copy("marked", VmStatus.ACTIVE);
    marked.setMoveWhileRunning(false);
    VmEntity iso = copy("iso", VmStatus.ACTIVE);
    VmEntity asleep = copy("asleep", VmStatus.SUSPENDED);
    VmEntity nowhere = copy("nowhere", VmStatus.ACTIVE);
    VmEntity deleted = copy("deleted", VmStatus.DELETED);
    when(vms.findByNodeId(eq(a.getId()), any()))
        .thenReturn(new PageImpl<>(List.of(vm, marked, iso, asleep, nowhere, deleted)));
    VmMoveCheck fine = new VmMoveCheck(true, List.of(), List.of(), Map.of(), 0);
    when(hypervisor.ask(eq(datacenterId), any(), any()))
        .thenReturn(
            Map.of(
                vm.getId(),
                fine,
                marked.getId(),
                fine,
                iso.getId(),
                new VmMoveCheck(true, List.of("ISO"), List.of("ISO"), Map.of(), 0),
                nowhere.getId(),
                new VmMoveCheck(
                    true,
                    List.of(),
                    List.of(),
                    Map.of(b.getId(), List.of("x"), c.getId(), List.of("x")),
                    0)));

    List<VmMoveReadiness> found = service.movable(datacenterId, a.getId());

    assertEquals(
        List.of("asleep NEVER", "iso NEVER", "marked WHEN_STOPPED", "nowhere NEVER", "web NOW"),
        found.stream().map(one -> one.getVmName() + " " + one.getState()).toList());
    assertTrue(
        found.stream()
            .allMatch(one -> one.getReasons().isEmpty() == "web".equals(one.getVmName())));
  }

  private VmEntity copy(String name, VmStatus status) {
    VmEntity copy = new VmEntity();
    copy.setId(UUID.randomUUID());
    copy.setName(name);
    copy.setExternalId(name);
    copy.setNodeId(a.getId());
    copy.setStatus(status);
    copy.setTenantDatacenterGrantId(vm.getTenantDatacenterGrantId());
    return copy;
  }

  @Test
  void aMoveThatHasEndedCannotBeCancelled() {
    assertThrows(IllegalStateException.class, () -> service.cancel(datacenterId, moveId));

    when(moves.cancel(moveId)).thenReturn(true);
    service.cancel(datacenterId, moveId);
    verify(audit).logAction(eq("vm:move-cancel"), any(), any(), eq(vm.getId()), any());
  }
}
