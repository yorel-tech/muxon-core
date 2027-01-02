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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.events.VmChangedEvent;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.MoveVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub;
import io.grpc.Status;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

class VmMoveJobsTest {

  private final UUID moveId = UUID.randomUUID();
  private final UUID jobId = UUID.randomUUID();
  private final VmMoves moves = mock(VmMoves.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final VMWorkflowServiceBlockingStub workflow = mock(VMWorkflowServiceBlockingStub.class);
  private final VmMoveJobs jobs =
      new VmMoveJobs(moves, vms, workflow, mock(PlatformTransactionManager.class));
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void prepare() {
    vm.setId(UUID.randomUUID());
    vm.setNodeId(UUID.randomUUID());
    vm.setExternalId("101");
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setStatus(VmStatus.STOPPED);
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(workflow.moveVM(any()))
        .thenReturn(JobResponse.newBuilder().setJobId(jobId.toString()).build());
  }

  private void open(VmMove.State state) {
    VmMove move = mock(VmMove.class);
    when(move.id()).thenReturn(moveId);
    when(move.state()).thenReturn(state);
    when(moves.openOf(vm.getId())).thenReturn(Optional.of(move));
  }

  @Test
  void aWaitingMoveStartsWhenTheVmIsStopped() {
    when(moves.begin(vm.getId())).thenReturn(Optional.of(moveId));

    jobs.onVmChanged(VmChangedEvent.of(vm, Instant.now()));

    ArgumentCaptor<MoveVMRequest> sent = ArgumentCaptor.forClass(MoveVMRequest.class);
    verify(workflow).moveVM(sent.capture());
    assertEquals(moveId.toString(), sent.getValue().getMoveId());
    assertEquals("101", sent.getValue().getExternalId());
    verify(moves).setFrom(moveId, vm.getNodeId());
    verify(moves).setJob(moveId, jobId);
  }

  @Test
  void aRunningVmDoesNotStartIt() {
    vm.setStatus(VmStatus.ACTIVE);

    jobs.onVmChanged(VmChangedEvent.of(vm, Instant.now()));

    verifyNoInteractions(moves);
  }

  @Test
  void withoutAWaitingMoveNothingStarts() {
    when(moves.begin(vm.getId())).thenReturn(Optional.empty());

    jobs.startWaiting(vm.getId());

    verifyNoInteractions(workflow);
  }

  @Test
  void aMoveThatTheOrchestratorDoesNotTakeWaitsOn() {
    when(moves.begin(vm.getId())).thenReturn(Optional.of(moveId));
    when(workflow.moveVM(any())).thenThrow(Status.UNAVAILABLE.asRuntimeException());

    jobs.startWaiting(vm.getId());

    verify(moves).waitAgain(moveId);
  }

  @Test
  void anOrchestratorOfTheReleaseBeforeIsExplained() {
    when(workflow.moveVM(any())).thenThrow(Status.UNIMPLEMENTED.asRuntimeException());

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> jobs.dispatch(moveId, vm));

    assertTrue(refused.getMessage().contains("upgrade"));
  }

  @Test
  void aStopCancelsARunningMoveButNotAWaitingOne() {
    open(VmMove.State.WAITING);
    assertFalse(jobs.isMoving(vm.getId()));
    jobs.makeWay(vm.getId());
    verify(moves, never()).cancel(any());
    jobs.giveUp(vm.getId());
    verify(moves).cancel(moveId);

    open(VmMove.State.RUNNING);
    assertTrue(jobs.isMoving(vm.getId()));
    jobs.makeWay(vm.getId());
    verify(moves, org.mockito.Mockito.times(2)).cancel(moveId);
  }

  @Test
  void theSweepStartsWhatADeadProcessLeft() {
    when(moves.vmsToMoveNow(anyLong())).thenReturn(List.of(vm.getId()));
    when(moves.begin(vm.getId())).thenReturn(Optional.of(moveId));

    jobs.sweep();

    verify(workflow).moveVM(any());
    verify(moves).endAbandoned(anyLong());
    verify(moves).removeEndedBefore(any());
  }
}
