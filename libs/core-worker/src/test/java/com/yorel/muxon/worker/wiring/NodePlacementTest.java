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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.VmRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class NodePlacementTest {

  private static final long GIB = 1024;

  private final VmRepository vms = mock(VmRepository.class);
  private final NodePlacement placement = new NodePlacement(vms);
  private final NodeEntity first = node("pve1", 64 * GIB, Node.StatusEnum.READY);
  private final NodeEntity second = node("pve2", 64 * GIB, Node.StatusEnum.READY);
  private final NodeEntity third = node("pve3", 64 * GIB, Node.StatusEnum.READY);
  private final List<NodeEntity> nodes = List.of(first, second, third);

  private static NodeEntity node(String name, long memoryMb, Node.StatusEnum status) {
    NodeEntity node = new NodeEntity(name);
    node.setId(UUID.randomUUID());
    node.setMemMb((int) memoryMb);
    node.setStatus(status);
    return node;
  }

  private static VmRepository.PlacedVm placed(NodeEntity node, long memoryMb) {
    VmRepository.PlacedVm vm = mock(VmRepository.PlacedVm.class);
    when(vm.getNodeId()).thenReturn(node.getId());
    when(vm.getSpec()).thenReturn("{\"compute\":{\"cpus\":1,\"memorySizeMb\":" + memoryMb + "}}");
    return vm;
  }

  /** A VM row that waits for its node. */
  private static VmEntity waiting(UUID id, VmStatus status) {
    VmEntity vm = mock(VmEntity.class);
    when(vm.getId()).thenReturn(id);
    when(vm.getStatus()).thenReturn(status);
    return vm;
  }

  private String chosen(UUID vmId) {
    return placement.choose(vmId, 4 * GIB, nodes).getName();
  }

  @Test
  void takesTheNodeWithTheMostMemoryLeft() {
    var stored = List.of(placed(first, 8 * GIB), placed(second, 2 * GIB), placed(third, 4 * GIB));
    when(vms.findPlacedOn(any(), any())).thenReturn(stored);

    assertEquals("pve2", chosen(UUID.randomUUID()));
  }

  @Test
  void vmsStillBeingBuiltAreSpreadAsWell() {
    List<VmEntity> building = new ArrayList<>();
    when(vms.findAllById(any())).thenReturn(building);

    List<String> picks =
        IntStream.range(0, 6)
            .mapToObj(
                i -> {
                  UUID id = UUID.randomUUID();
                  String name = chosen(id);
                  building.add(waiting(id, VmStatus.PENDING));
                  return name;
                })
            .toList();

    assertEquals(List.of("pve1", "pve2", "pve3", "pve1", "pve2", "pve3"), picks);
  }

  @Test
  void aFailedVmFreesItsPick() {
    UUID failed = UUID.randomUUID();
    assertEquals("pve1", chosen(failed));
    List<VmEntity> rows = List.of(waiting(failed, VmStatus.ERROR));
    when(vms.findAllById(any())).thenReturn(rows);

    assertEquals("pve1", chosen(UUID.randomUUID()));
  }

  @Test
  void askingAgainForTheSameVmDoesNotCountItTwice() {
    UUID retried = UUID.randomUUID();

    assertEquals("pve1", chosen(retried));
    assertEquals("pve1", chosen(retried));
  }

  @Test
  void aNodeThatIsDownGetsNothing() {
    NodeEntity down = node("pve0", 512 * GIB, Node.StatusEnum.DOWN);

    assertEquals("pve1", placement.choose(UUID.randomUUID(), GIB, List.of(down, first)).getName());
  }

  @Test
  void withNoReadyNodeItStillPicksOne() {
    NodeEntity down = node("pve0", 64 * GIB, Node.StatusEnum.DOWN);

    assertEquals("pve0", placement.choose(UUID.randomUUID(), GIB, List.of(down)).getName());
  }
}
