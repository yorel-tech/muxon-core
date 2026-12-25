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
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.VmComputeSize;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Picks the node for a new VM: of the ready nodes, the one with the most memory not yet given to a
 * VM. Between equals it takes the one with the fewest VMs.
 *
 * <p>A VM's node is stored only some time after the provider has built it, so the picks made here
 * are remembered until then. That memory is per process: it assumes one worker creates VMs.
 */
@Component
public class NodePlacement {

  private record Reservation(UUID nodeId, long memoryMb) {}

  private static final class Load {
    private long memoryMb;
    private int vms;

    private void add(long memory) {
      memoryMb += memory;
      vms++;
    }
  }

  private final VmRepository vmRepository;
  private final Map<UUID, Reservation> reservations = new HashMap<>();

  public NodePlacement(VmRepository vmRepository) {
    this.vmRepository = vmRepository;
  }

  /**
   * @param vmId the VM to place; asking again for the same VM replaces the earlier pick
   * @param memoryMb the memory the VM asks for
   * @param candidates the nodes it may go on, not empty
   */
  public synchronized NodeEntity choose(UUID vmId, long memoryMb, List<NodeEntity> candidates) {
    List<NodeEntity> ready = candidates.stream().filter(NodeEntity::isActive).toList();
    List<NodeEntity> nodes = ready.isEmpty() ? candidates : ready;

    reservations.remove(vmId);
    forgetSettledReservations();
    Map<UUID, Load> loads =
        nodes.stream().collect(Collectors.toMap(NodeEntity::getId, node -> new Load()));
    vmRepository
        .findPlacedOn(loads.keySet(), VmStatus.DELETED)
        .forEach(
            vm -> loads.get(vm.getNodeId()).add(VmComputeSize.fromSpec(vm.getSpec()).memoryMb()));
    reservations
        .values()
        .forEach(
            reservation -> {
              Load load = loads.get(reservation.nodeId());
              if (load != null) {
                load.add(reservation.memoryMb());
              }
            });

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
    reservations.put(vmId, new Reservation(chosen.getId(), memoryMb));
    return chosen;
  }

  /** A pick is settled once the VM's node is stored, or the VM failed or is gone. */
  private void forgetSettledReservations() {
    if (reservations.isEmpty()) {
      return;
    }
    Map<UUID, VmEntity> stored =
        vmRepository.findAllById(reservations.keySet()).stream()
            .collect(Collectors.toMap(VmEntity::getId, vm -> vm));
    reservations
        .keySet()
        .removeIf(
            vmId -> {
              VmEntity vm = stored.get(vmId);
              return vm == null
                  || vm.getNodeId() != null
                  || vm.getStatus() == VmStatus.ERROR
                  || vm.getStatus() == VmStatus.DELETED;
            });
  }

  private static long totalMemoryMb(NodeEntity node) {
    return node.getMemMb() == null ? 0 : node.getMemMb();
  }
}
