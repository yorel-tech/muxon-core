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

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.claims.SingleCopy;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.events.VmChangedEvent;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.MoveVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/** Starts the jobs of moves, also of those that wait until their VM is stopped. */
@Component
public class VmMoveJobs {

  private static final Logger log = LoggerFactory.getLogger(VmMoveJobs.class);

  private static final Duration KEPT = Duration.ofDays(90);

  /** How long a move may be without a job, and the news of its end may take. */
  private static final long GRACE_SECONDS = 300;

  private static final long RETRY_SECONDS = 600;

  private final VmMoves moves;
  private final VmRepository vms;
  private final VMWorkflowServiceBlockingStub workflow;
  private final TransactionTemplate ownTransaction;

  public VmMoveJobs(
      VmMoves moves,
      VmRepository vms,
      VMWorkflowServiceBlockingStub workflow,
      PlatformTransactionManager transactions) {
    this.moves = moves;
    this.vms = vms;
    this.workflow = workflow;
    this.ownTransaction = new TransactionTemplate(transactions);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Whether the VM is on its way to another server right now. */
  public boolean isMoving(UUID vmId) {
    return moves.openOf(vmId).filter(move -> move.state() == VmMove.State.RUNNING).isPresent();
  }

  /** Cancels a running move, because somebody wants to stop or restart the VM. */
  public void makeWay(UUID vmId) {
    moves
        .openOf(vmId)
        .filter(move -> move.state() == VmMove.State.RUNNING)
        .ifPresent(move -> moves.cancel(move.id()));
  }

  /** Cancels a running or waiting move, because the VM is to be deleted. */
  public void giveUp(UUID vmId) {
    moves.openOf(vmId).ifPresent(move -> moves.cancel(move.id()));
  }

  /**
   * Creates the job of a running move.
   *
   * @throws RuntimeException if the orchestrator does not take it. The move is still open then.
   */
  void dispatch(UUID moveId, VmEntity vm) {
    JobResponse job;
    try {
      job =
          workflow.moveVM(
              MoveVMRequest.newBuilder()
                  .setVmId(vm.getId().toString())
                  .setExternalId(vm.getExternalId() == null ? "" : vm.getExternalId())
                  .setGrantId(vm.getTenantDatacenterGrantId().toString())
                  .setMoveId(moveId.toString())
                  .build());
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() == Status.Code.UNIMPLEMENTED) {
        throw new IllegalStateException(
            "VMs can be moved once the upgrade of Muxon is done on all servers.", e);
      }
      throw e;
    }
    UUID jobId = UUID.fromString(job.getJobId());
    ownTransaction.executeWithoutResult(tx -> moves.setJob(moveId, jobId));
  }

  /** Starts the waiting move of a VM that is stopped, if it has one. */
  public void startWaiting(UUID vmId) {
    Optional<UUID> begun = ownTransaction.execute(tx -> moves.begin(vmId));
    if (begun.isEmpty()) {
      return;
    }
    UUID moveId = begun.get();
    try {
      VmEntity vm = vms.findById(vmId).orElseThrow();
      ownTransaction.executeWithoutResult(tx -> moves.setFrom(moveId, vm.getNodeId()));
      dispatch(moveId, vm);
      log.info("VM {} is stopped, so its waiting move {} starts", vmId, moveId);
    } catch (RuntimeException e) {
      log.warn("Waiting move {} of VM {} did not start: {}", moveId, vmId, e.getMessage());
      ownTransaction.executeWithoutResult(tx -> moves.waitAgain(moveId));
    }
  }

  @TransactionalEventListener
  public void onVmChanged(VmChangedEvent event) {
    if (event.status() == VmStatus.STOPPED) {
      startWaiting(event.vmId());
    }
  }

  /** Does what a process that died has left undone. */
  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.moves.initial-delay-ms:60000}",
      fixedDelayString = "${muxon.moves.interval-ms:60000}")
  public void sweep() {
    moves.vmsToMoveNow(RETRY_SECONDS).forEach(this::startWaiting);
    int ended = moves.endAbandoned(GRACE_SECONDS);
    if (ended > 0) {
      log.warn("Ended {} moves of VMs that nobody works on any more", ended);
    }
    moves.removeEndedBefore(Instant.now().minus(KEPT));
  }
}
