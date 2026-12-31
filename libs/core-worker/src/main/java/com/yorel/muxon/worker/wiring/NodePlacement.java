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

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.claims.VmPlacements.Placement;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.VmComputeSize;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Picks the node for a new VM: of the ready nodes, the one with the most memory not yet given to a
 * VM. Between equals it takes the one with the fewest VMs.
 *
 * <p>A VM's node is stored only some time after the provider has built it, so the picks made here
 * are kept in {@link VmPlacements} until then, where all orchestrators see them.
 */
@Component
public class NodePlacement {

  private static final class Load {
    private long memoryMb;
    private int vms;

    private void add(long memory) {
      memoryMb += memory;
      vms++;
    }
  }

  private final VmRepository vmRepository;
  private final VmPlacements placements;

  public NodePlacement(VmRepository vmRepository, VmPlacements placements) {
    this.vmRepository = vmRepository;
    this.placements = placements;
  }

  /**
   * @param vmId the VM to place; asking again for the same VM gives the same node, unless it went
   *     down
   * @param memoryMb the memory the VM asks for
   * @param candidates the nodes it may go on, not empty
   */
  public NodeEntity choose(UUID vmId, long memoryMb, List<NodeEntity> candidates) {
    List<UUID> groups = candidates.stream().map(NodePlacement::groupOf).toList();
    return placements.choose(groups, () -> chooseAlone(vmId, memoryMb, candidates));
  }

  private NodeEntity chooseAlone(UUID vmId, long memoryMb, List<NodeEntity> candidates) {
    List<NodeEntity> ready = candidates.stream().filter(NodeEntity::isActive).toList();
    List<NodeEntity> nodes = ready.isEmpty() ? candidates : ready;

    placements.removeSettled();
    Optional<NodeEntity> earlier =
        placements
            .nodeOf(vmId)
            .flatMap(id -> nodes.stream().filter(node -> node.getId().equals(id)).findFirst());
    if (earlier.isPresent()) {
      return earlier.get();
    }
    Map<UUID, Load> loads =
        nodes.stream().collect(Collectors.toMap(NodeEntity::getId, node -> new Load()));
    vmRepository
        .findPlacedOn(loads.keySet(), VmStatus.DELETED)
        .forEach(
            vm -> loads.get(vm.getNodeId()).add(VmComputeSize.fromSpec(vm.getSpec()).memoryMb()));
    placements
        .on(loads.keySet(), vmId)
        .forEach(placement -> loads.get(placement.nodeId()).add(placement.memoryMb()));

    Comparator<NodeEntity> mostFreeMemory =
        Comparator.comparingLong(
            (NodeEntity node) -> totalMemoryMb(node) - loads.get(node.getId()).memoryMb);
    NodeEntity chosen =
        nodes.stream()
            .min(
                mostFreeMemory
                    .reversed()
                    .thenComparingInt(node -> loads.get(node.getId()).vms)
                    .thenComparing(NodeEntity::getName))
            .orElseThrow();
    placements.save(vmId, new Placement(chosen.getId(), memoryMb));
    return chosen;
  }

  private static UUID groupOf(NodeEntity node) {
    return node.getCluster() != null ? node.getCluster().getId() : node.getProvider().getId();
  }

  private static long totalMemoryMb(NodeEntity node) {
    return node.getMemMb() == null ? 0 : node.getMemMb();
  }
}
