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

import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.MoveRequest;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.NodeChoice;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveCheckRequest;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.worker.JobEventPublisher;
import com.yorel.muxon.worker.wiring.NodeMoveSlots;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Moves VMs to other nodes, as the rows in {@code vm_moves} say. */
@Component
class VmMoveCommands {

  private static final Logger log = LoggerFactory.getLogger(VmMoveCommands.class);

  private static final String MOVING = "moving";

  /** What a tenant may read, so it names no server. */
  private static final String WAITS_FOR_TURN = "Waiting for other moves";

  private static final String MOVES = "Moving the VM to another server";

  enum Ending {
    DONE,
    FAILED,
    CANCELLED
  }

  /**
   * @param event the payload of the event that ends the move, or null when it has not ended
   * @param error why the command failed, or null
   */
  record Outcome(Ending ending, Map<String, Object> event, String error) {}

  private final TenantAwareVmProviderRegistry providers;
  private final NodeRepository nodes;
  private final VmMoves moves;
  private final PlacementStore store;
  private final VmPlacements placements;
  private final NodeMoveSlots slots;
  private final JobEventPublisher jobs;
  private final Duration timeout;

  VmMoveCommands(
      TenantAwareVmProviderRegistry providers,
      NodeRepository nodes,
      VmMoves moves,
      PlacementStore store,
      VmPlacements placements,
      NodeMoveSlots slots,
      JobEventPublisher jobs,
      @Value("${muxon.worker.move-timeout-minutes:360}") long timeoutMinutes) {
    this.providers = providers;
    this.nodes = nodes;
    this.moves = moves;
    this.store = store;
    this.placements = placements;
    this.slots = slots;
    this.jobs = jobs;
    this.timeout = Duration.ofMinutes(timeoutMinutes);
  }

  Outcome run(CommandMessage command, VmEntity vm) {
    UUID moveId = UUID.fromString(String.valueOf(command.payload().get("moveId")));
    VmMove move = moves.find(moveId).orElse(null);
    if (move == null || move.state() != VmMove.State.RUNNING) {
      return new Outcome(Ending.CANCELLED, null, null);
    }
    UUID jobId = jobId(command);
    try (JobEventPublisher.KeepAlive alive = jobs.keepAlive(command, jobId)) {
      return run(command, jobId, vm, move);
    } catch (NoNodeFitsException e) {
      return failed(move, null, e.getMessage());
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      log.error("Move of VM {} failed: {}", vm.getId(), e.getMessage(), e);
      return failed(move, null, String.valueOf(e.getMessage()));
    }
  }

  private static UUID jobId(CommandMessage command) {
    Object id = command.payload().get("jobId");
    return id == null ? null : UUID.fromString(id.toString());
  }

  private Outcome run(CommandMessage command, UUID jobId, VmEntity vm, VmMove move) {
    UUID grantId = vm.getTenantDatacenterGrantId();
    VmProvider provider =
        providers
            .resolveProviderForTenantDatacenter(grantId)
            .orElseThrow(() -> new IllegalStateException("No provider available for datacenter"));
    List<NodeEntity> cluster = nodes.findByGrantId(grantId);
    // An earlier attempt got as far as the hypervisor. Only that can say how it went.
    boolean resumed = Boolean.TRUE.equals(CommandCheckpoint.current().state().get(MOVING));
    if (!resumed) {
      if (moves.isCancelRequested(move.id())) {
        return cancelled(move, null);
      }
      VmMoveCheck check =
          provider
              .checkMove(
                  new VmMoveCheckRequest(
                      vm.getId(),
                      vm.getExternalId(),
                      cluster.stream()
                          .filter(node -> !node.getId().equals(vm.getNodeId()))
                          .map(VmMoveCommands::named)
                          .toList()))
              .join();
      if (check.running() && mayOnlyMoveStopped(vm)) {
        if (move.whenStopped()) {
          log.info("VM {} runs again, so its move waits for the next stop", vm.getId());
          moves.waitAgain(move.id());
          return new Outcome(Ending.CANCELLED, null, null);
        }
        return failed(move, null, "The VM must not be moved while it runs");
      }
      if (!check.obstacles().isEmpty()) {
        return failed(move, null, String.join(" ", check.obstacles()));
      }
      choose(vm, move, cluster, check);
      move = moves.find(move.id()).orElse(move);
    }
    return carryOut(command, jobId, vm, move, cluster, provider, resumed);
  }

  private boolean mayOnlyMoveStopped(VmEntity vm) {
    return !vm.isMoveWhileRunning() || !store.devicesOf(vm.getId()).isEmpty();
  }

  /** Takes the best node, or keeps the one that the API has taken, and holds a place there. */
  private void choose(VmEntity vm, VmMove move, List<NodeEntity> cluster, VmMoveCheck check) {
    List<UUID> groups =
        cluster.stream()
            .map(NodeEntity::getCluster)
            .filter(Objects::nonNull)
            .map(group -> group.getId())
            .distinct()
            .toList();
    placements.choose(
        groups,
        () -> {
          MoveRequest request =
              store
                  .moveRequest(vm.getId(), check.running())
                  .orElseThrow(() -> new IllegalStateException("The VM is gone"))
                  .with(check.obstaclesByNode());
          PlacedVm place =
              NodeChoice.chooseForMove(
                  store.load(
                      vm.getTenantDatacenterGrantId(),
                      cluster.stream().map(NodeEntity::getId).toList(),
                      List.of(vm.getId())),
                  request,
                  move.wantedNodeId() != null ? move.wantedNodeId() : move.toNodeId(),
                  move.wantedNodeId() == null || move.whenStopped());
          moves.reserve(move.id(), place);
          return place;
        });
  }

  private Outcome carryOut(
      CommandMessage command,
      UUID jobId,
      VmEntity vm,
      VmMove move,
      List<NodeEntity> cluster,
      VmProvider provider,
      boolean resumed) {
    Watcher watcher = new Watcher(command, jobId, move.id());
    List<String> places = List.of(slot(move.fromNodeId(), vm), slot(move.toNodeId(), vm));
    jobs.step(command, jobId, WAITS_FOR_TURN);
    Optional<VmMoveResult> result =
        slots.move(
            places,
            // A move that has begun must be followed to its end, which the driver sees to.
            () -> !resumed && watcher.isCancelled(),
            () -> {
              CommandCheckpoint.current().put(Map.of(MOVING, true));
              jobs.step(command, jobId, MOVES);
              log.info("Moving VM {} to node {}", vm.getId(), move.toNodeId());
              return provider
                  .moveVm(
                      new VmMoveRequest(
                          vm.getId(),
                          vm.getExternalId(),
                          vm.getNodeId(),
                          move.toNodeId(),
                          cluster.stream().map(VmMoveCommands::named).toList(),
                          picked(vm, move),
                          resumed,
                          timeout,
                          watcher))
                  .join();
            });
    if (result.isEmpty()) {
      return cancelled(move, null);
    }
    VmMoveResult end = result.get();
    log.info("Move of VM {} ended: {} {}", vm.getId(), end.outcome(), end.error());
    return switch (end.outcome()) {
      case MOVED ->
          new Outcome(Ending.DONE, event(move, VmMove.State.DONE, end.nodeId(), null), null);
      case CANCELLED -> cancelled(move, end.nodeId());
      case FAILED -> failed(move, end.nodeId(), end.error());
    };
  }

  /** What the VM gets on its new node, where the hypervisor does not pick it. */
  private List<AttachedDevice> picked(VmEntity vm, VmMove move) {
    Map<UUID, String> names = new HashMap<>();
    store
        .vmDevices(List.of(vm.getId()))
        .forEach(device -> names.put(device.typeId(), device.typeName()));
    return move.devices().stream()
        .filter(device -> device.address() != null)
        .map(
            device ->
                new AttachedDevice(
                    names.get(device.typeId()), device.source(), device.address(), null))
        .toList();
  }

  private static String slot(UUID nodeId, VmEntity vm) {
    return nodeId == null ? "of-vm/" + vm.getId() : nodeId.toString();
  }

  private static VmMoveNode named(NodeEntity node) {
    String external = node.getExternalId();
    return new VmMoveNode(
        node.getId(), external == null || external.isBlank() ? node.getName() : external);
  }

  private static Outcome failed(VmMove move, UUID nodeId, String error) {
    return new Outcome(
        Ending.FAILED, event(move, VmMove.State.FAILED, nodeId, error), String.valueOf(error));
  }

  private static Outcome cancelled(VmMove move, UUID nodeId) {
    return new Outcome(Ending.CANCELLED, event(move, VmMove.State.CANCELLED, nodeId, null), null);
  }

  private static Map<String, Object> event(
      VmMove move, VmMove.State state, UUID nodeId, String error) {
    Map<String, Object> event = new HashMap<>();
    event.put("move_id", move.id().toString());
    event.put("state", state.name());
    if (nodeId != null) {
      event.put("node_id", nodeId.toString());
    }
    if (error != null) {
      event.put("error", error);
    }
    return event;
  }

  /** Trouble with the database must not end a move that the hypervisor carries on with. */
  private final class Watcher implements VmMoveRequest.Watcher {

    private static final int STEP = 2;

    private final CommandMessage command;
    private final UUID jobId;
    private final UUID moveId;
    private int reported = -STEP;

    Watcher(CommandMessage command, UUID jobId, UUID moveId) {
      this.command = command;
      this.jobId = jobId;
      this.moveId = moveId;
    }

    @Override
    public void progress(int percent) {
      if (Math.abs(percent - reported) < STEP) {
        return;
      }
      try {
        jobs.progress(command, jobId, percent);
        reported = percent;
      } catch (RuntimeException e) {
        log.warn("Progress of job {} was not stored: {}", jobId, e.getMessage());
      }
    }

    @Override
    public boolean isCancelled() {
      try {
        return moves.isCancelRequested(moveId);
      } catch (RuntimeException e) {
        log.warn("Could not see whether move {} is cancelled: {}", moveId, e.getMessage());
        return false;
      }
    }
  }
}
