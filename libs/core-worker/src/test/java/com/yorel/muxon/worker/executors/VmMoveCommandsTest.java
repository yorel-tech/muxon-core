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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.MoveRequest;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmDevice;
import com.yorel.muxon.db.placement.VmTraits;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.JobEventPublisher;
import com.yorel.muxon.worker.executors.VmMoveCommands.Ending;
import com.yorel.muxon.worker.executors.VmMoveCommands.Outcome;
import com.yorel.muxon.worker.wiring.NodeMoveSlots;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class VmMoveCommandsTest {

  private static final UUID GRANT = UUID.randomUUID();
  private static final UUID MOVE = UUID.randomUUID();
  private static final UUID GPU = UUID.randomUUID();
  private static final UUID JOB = UUID.randomUUID();
  private static final VmMoveCheck FINE = new VmMoveCheck(true, List.of(), List.of(), Map.of(), 0);

  private final TenantAwareVmProviderRegistry providers = mock(TenantAwareVmProviderRegistry.class);
  private final NodeRepository nodeRepository = mock(NodeRepository.class);
  private final VmMoves moves = mock(VmMoves.class);
  private final PlacementStore store = mock(PlacementStore.class);
  private final VmPlacements placements = mock(VmPlacements.class);
  private final JobEventPublisher jobs = mock(JobEventPublisher.class);
  private final VmProvider provider = mock(VmProvider.class);
  private final NodeEntity a = node("pve1");
  private final NodeEntity b = node("pve2");
  private final NodeEntity c = node("pve3");
  private final VmEntity vm = new VmEntity();
  private final VmMoveCommands commands =
      new VmMoveCommands(
          providers,
          nodeRepository,
          moves,
          store,
          placements,
          new NodeMoveSlots(1, ExclusiveWork.withinProcess()),
          jobs,
          360);

  private static NodeEntity node(String name) {
    NodeEntity node = new NodeEntity(name);
    node.setId(UUID.randomUUID());
    node.setExternalId(name);
    NodeClusterEntity cluster = new NodeClusterEntity();
    cluster.setId(new UUID(1, 1));
    node.setCluster(cluster);
    return node;
  }

  @BeforeEach
  void prepare() {
    vm.setId(UUID.randomUUID());
    vm.setExternalId("101");
    vm.setNodeId(a.getId());
    vm.setTenantDatacenterGrantId(GRANT);
    when(jobs.keepAlive(any(), any())).thenReturn(() -> {});
    when(providers.resolveProviderForTenantDatacenter(GRANT)).thenReturn(Optional.of(provider));
    when(nodeRepository.findByGrantId(GRANT)).thenReturn(List.of(a, b, c));
    when(placements.choose(any(), any()))
        .thenAnswer(call -> ((Supplier<?>) call.getArgument(1)).get());
    when(store.moveRequest(eq(vm.getId()), any(Boolean.class)))
        .thenReturn(
            Optional.of(
                new MoveRequest(
                    new PlacementRequest(
                        vm.getId(),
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
    when(store.load(eq(GRANT), any(), eq(List.of(vm.getId()))))
        .thenReturn(
            new ClusterState(
                List.of(state(a, 64), state(b, 32), state(c, 64)),
                List.of(),
                List.of(),
                Set.of(),
                false));
    checked(FINE);
    when(provider.moveVm(any()))
        .thenAnswer(
            call ->
                CompletableFuture.completedFuture(
                    VmMoveResult.moved(call.<VmMoveRequest>getArgument(0).targetNodeId())));
  }

  private static NodeState state(NodeEntity node, int gib) {
    return new NodeState(
        node.getId(), node.getName(), true, gib * 1024L, 8, null, null, null, null, 0, 0, 0);
  }

  private void checked(VmMoveCheck check) {
    when(provider.checkMove(any())).thenReturn(CompletableFuture.completedFuture(check));
  }

  private VmMove move(UUID to, UUID wanted, boolean whenStopped, List<HeldDevice> devices) {
    return new VmMove(
        MOVE,
        vm.getId(),
        UUID.randomUUID(),
        a.getId(),
        to,
        wanted,
        VmMove.Cause.ADMIN,
        VmMove.State.RUNNING,
        whenStopped,
        false,
        devices,
        0L,
        null,
        null,
        null,
        JOB,
        Instant.now(),
        Instant.now(),
        null);
  }

  private void stored(VmMove first, VmMove... later) {
    when(moves.find(MOVE)).thenReturn(Optional.of(first));
    if (later.length > 0) {
      when(moves.find(MOVE)).thenReturn(Optional.of(first), Optional.of(later[0]));
    }
  }

  private Outcome run() {
    return commands.run(
        CommandMessage.builder()
            .id(UUID.randomUUID())
            .queueType(VmQueueCommands.MOVE)
            .entityType(EntityType.VM)
            .entityId(vm.getId())
            .payload(Map.of("moveId", MOVE.toString(), "jobId", JOB.toString()))
            .build(),
        vm);
  }

  private PlacedVm reserved() {
    ArgumentCaptor<PlacedVm> place = ArgumentCaptor.forClass(PlacedVm.class);
    verify(moves).reserve(eq(MOVE), place.capture());
    return place.getValue();
  }

  private VmMoveRequest sent() {
    ArgumentCaptor<VmMoveRequest> request = ArgumentCaptor.forClass(VmMoveRequest.class);
    verify(provider).moveVm(request.capture());
    return request.getValue();
  }

  @Test
  void holdsAPlaceOnTheBestNodeAndMovesTheVmThere() {
    stored(
        move(null, null, false, List.of()),
        move(c.getId(), null, false, List.of(new HeldDevice(GPU, "10de:2330", "0000:01:00.0"))));

    when(store.vmDevices(List.of(vm.getId())))
        .thenReturn(
            List.of(
                new VmDevice(
                    vm.getId(), 0, GPU, "gpu", false, "10de:2330", "0000:82:00.0", null, null)));

    Outcome outcome = run();

    assertEquals(c.getId(), reserved().nodeId());
    assertEquals(c.getId(), sent().targetNodeId());
    assertEquals(
        List.of(new AttachedDevice("gpu", "10de:2330", "0000:01:00.0", null)), sent().devices());
    assertEquals(360, sent().timeout().toMinutes());
    assertEquals(Ending.DONE, outcome.ending());
    assertEquals("DONE", outcome.event().get("state"));
    assertEquals(c.getId().toString(), outcome.event().get("node_id"));
  }

  @Test
  void theWantedNodeIsNotReplacedByAnother() {
    checked(new VmMoveCheck(true, List.of(), List.of(), Map.of(b.getId(), List.of("no")), 0));
    stored(move(b.getId(), b.getId(), false, List.of()));

    Outcome outcome = run();

    assertEquals(Ending.FAILED, outcome.ending());
    assertTrue(outcome.error().contains("pve2"), outcome.error());
    verify(provider, never()).moveVm(any());
  }

  @Test
  void aMoveThatWaitedTakesAnotherNodeWhenTheWantedOneNoLongerFits() {
    checked(new VmMoveCheck(false, List.of(), List.of(), Map.of(b.getId(), List.of("no")), 0));
    stored(move(null, b.getId(), true, List.of()), move(c.getId(), b.getId(), true, List.of()));

    assertEquals(Ending.DONE, run().ending());
    assertEquals(c.getId(), reserved().nodeId());
  }

  @Test
  void whatTheHypervisorRefusesIsNotTried() {
    checked(new VmMoveCheck(true, List.of("An ISO is attached."), List.of(), Map.of(), 0));
    stored(move(null, null, false, List.of()));

    Outcome outcome = run();

    assertEquals("An ISO is attached.", outcome.error());
    assertNull(outcome.event().get("node_id"));
    verify(provider, never()).moveVm(any());
  }

  @Test
  void aMarkedVmThatRunsAgainWaitsForTheNextStop() {
    vm.setMoveWhileRunning(false);
    stored(move(null, null, true, List.of()));

    Outcome outcome = run();

    assertEquals(Ending.CANCELLED, outcome.ending());
    assertNull(outcome.event());
    verify(moves).waitAgain(MOVE);
    verify(provider, never()).moveVm(any());
  }

  @Test
  void aMarkedVmAndOneWithDevicesAreNotMovedWhileTheyRun() {
    vm.setMoveWhileRunning(false);
    stored(move(null, null, false, List.of()));
    assertEquals(Ending.FAILED, run().ending());

    vm.setMoveWhileRunning(true);
    when(store.devicesOf(vm.getId())).thenReturn(List.of(new AttachedDevice("gpu", "x", null, 0)));
    assertEquals(Ending.FAILED, run().ending());
    verify(provider, never()).moveVm(any());
  }

  @Test
  void aCancelledMoveDoesNotBegin() {
    when(moves.isCancelRequested(MOVE)).thenReturn(true);
    stored(move(null, null, false, List.of()));

    Outcome outcome = run();

    assertEquals(Ending.CANCELLED, outcome.ending());
    assertEquals("CANCELLED", outcome.event().get("state"));
    verify(provider, never()).checkMove(any());
  }

  @Test
  void aFailedMoveReportsWhereTheVmIs() {
    doReturn(CompletableFuture.completedFuture(VmMoveResult.failed(a.getId(), "aborted")))
        .when(provider)
        .moveVm(any());
    stored(move(null, null, false, List.of()), move(c.getId(), null, false, List.of()));

    Outcome outcome = run();

    assertEquals(Ending.FAILED, outcome.ending());
    assertEquals("aborted", outcome.event().get("error"));
    assertEquals(a.getId().toString(), outcome.event().get("node_id"));
  }

  @Test
  void theNextWorkerGoesOnWithoutChoosingAgain() {
    when(moves.isCancelRequested(MOVE)).thenReturn(true);
    stored(move(c.getId(), null, false, List.of()));
    CommandCheckpoint checkpoint =
        new CommandCheckpoint() {
          private Map<String, Object> state = Map.of("moving", true);

          @Override
          public Map<String, Object> state() {
            return state;
          }

          @Override
          public void save(Map<String, Object> state) {
            this.state = new HashMap<>(state);
          }
        };

    Outcome outcome = checkpoint.during(this::run);

    assertEquals(Ending.DONE, outcome.ending());
    assertTrue(sent().resumed());
    verify(provider, never()).checkMove(any());
    verify(moves, never()).reserve(any(), any());
  }

  @Test
  void progressIsReportedInStepsAndTroubleWithTheDatabaseDoesNotStopTheMove() {
    stored(move(null, null, false, List.of()), move(c.getId(), null, false, List.of()));
    doAnswer(
            call -> {
              VmMoveRequest request = call.getArgument(0);
              request.watcher().progress(10);
              request.watcher().progress(11);
              request.watcher().progress(40);
              when(moves.isCancelRequested(MOVE)).thenThrow(new IllegalStateException("gone"));
              assertFalse(request.watcher().isCancelled());
              return CompletableFuture.completedFuture(VmMoveResult.moved(c.getId()));
            })
        .when(provider)
        .moveVm(any());

    assertEquals(Ending.DONE, run().ending());
    verify(jobs).progress(any(), eq(JOB), eq(10));
    verify(jobs).progress(any(), eq(JOB), eq(40));
    verify(jobs, never()).progress(any(), any(), eq(11));
    verify(jobs, org.mockito.Mockito.times(2)).progress(any(), any(), anyInt());
  }

  @Test
  void aMoveThatIsOverIsNotRepeated() {
    when(moves.find(MOVE)).thenReturn(Optional.empty());

    assertNull(run().event());
    verify(provider, never()).moveVm(any());
  }
}
