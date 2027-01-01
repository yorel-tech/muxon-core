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
package com.yorel.muxon.worker.wiring;

import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.claims.VmPlacements.Placement;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.placement.NodeChoice;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Picks the node for a new VM with {@link NodeChoice}, on every hypervisor alike.
 *
 * <p>A VM's node is stored only some time after the provider has built it, so the picks made here
 * are kept in {@link VmPlacements} until then, where all orchestrators see them.
 */
@Component
public class NodePlacement {

  private final PlacementStore store;
  private final VmPlacements placements;

  public NodePlacement(PlacementStore store, VmPlacements placements) {
    this.store = store;
    this.placements = placements;
  }

  /**
   * @param vmId the VM to place; asking again for the same VM gives the same node, unless it went
   *     down
   * @param candidates the nodes it may go on, not empty
   * @throws com.yorel.muxon.db.placement.NoNodeFitsException if a rule keeps the VM off all of them
   */
  public NodeEntity choose(UUID grantId, UUID vmId, List<NodeEntity> candidates) {
    List<UUID> groups = candidates.stream().map(NodePlacement::groupOf).toList();
    return placements.choose(groups, () -> chooseAlone(grantId, vmId, candidates));
  }

  private NodeEntity chooseAlone(UUID grantId, UUID vmId, List<NodeEntity> candidates) {
    List<NodeEntity> ready = candidates.stream().filter(NodeEntity::isActive).toList();
    placements.removeSettled();
    Optional<NodeEntity> earlier =
        placements.nodeOf(vmId).flatMap(id -> find(ready.isEmpty() ? candidates : ready, id));
    if (earlier.isPresent()) {
      return earlier.get();
    }
    PlacementRequest request =
        store.requests(List.of(vmId)).stream()
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("VM " + vmId + " is gone"));
    PlacedVm placed =
        NodeChoice.choose(
            store.load(grantId, candidates.stream().map(NodeEntity::getId).toList(), List.of(vmId)),
            request);
    placements.save(vmId, new Placement(placed.nodeId(), placed.memoryMb()));
    store.saveDevices(placed);
    return find(candidates, placed.nodeId()).orElseThrow();
  }

  private static Optional<NodeEntity> find(List<NodeEntity> nodes, UUID id) {
    return nodes.stream().filter(node -> node.getId().equals(id)).findFirst();
  }

  private static UUID groupOf(NodeEntity node) {
    return node.getCluster() != null ? node.getCluster().getId() : node.getProvider().getId();
  }
}
