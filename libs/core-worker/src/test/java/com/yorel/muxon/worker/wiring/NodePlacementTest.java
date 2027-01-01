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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.placement.VmTraits;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class NodePlacementTest {

  private static final long GIB = 1024;

  /** Stands in for the table; its queries are tested on PostgreSQL. */
  private final class InMemory extends VmPlacements {
    private final Map<UUID, Placement> rows = new HashMap<>();

    private InMemory() {
      super(null, null);
    }

    @Override
    public <T> T choose(Collection<UUID> nodeGroups, Supplier<T> choice) {
      return choice.get();
    }

    @Override
    public void removeSettled() {
      rows.keySet().removeAll(settled);
    }

    @Override
    public Optional<UUID> nodeOf(UUID vmId) {
      return Optional.ofNullable(rows.get(vmId)).map(Placement::nodeId);
    }

    @Override
    public void save(UUID vmId, Placement placement) {
      rows.put(vmId, placement);
    }
  }

  private static final NodeClusterEntity CLUSTER = new NodeClusterEntity("lab");

  private final Set<UUID> settled = new HashSet<>();
  private final List<PlacedVm> stored = new ArrayList<>();
  private final InMemory picks = new InMemory();
  private final PlacementStore store = mock(PlacementStore.class);
  private final NodePlacement placement = new NodePlacement(store, picks);
  private GroupRule group;
  private final NodeEntity first = node("pve1", 64 * GIB, Node.StatusEnum.READY);
  private final NodeEntity second = node("pve2", 64 * GIB, Node.StatusEnum.READY);
  private final NodeEntity third = node("pve3", 64 * GIB, Node.StatusEnum.READY);
  private final List<NodeEntity> nodes = List.of(first, second, third);
  private List<NodeEntity> known = nodes;

  private static NodeEntity node(String name, long memoryMb, Node.StatusEnum status) {
    NodeEntity node = new NodeEntity(name);
    node.setId(UUID.randomUUID());
    node.setMemMb((int) memoryMb);
    node.setStatus(status);
    node.setCluster(CLUSTER);
    return node;
  }

  private NodePlacementTest() {
    when(store.requests(any()))
        .thenAnswer(
            call ->
                call.<Collection<UUID>>getArgument(0).stream()
                    .map(
                        id ->
                            new PlacementRequest(
                                id,
                                "vm",
                                4 * GIB,
                                1,
                                new VmTraits(null, null, null, Set.of()),
                                group,
                                null,
                                List.of(),
                                Set.of()))
                    .toList());
    when(store.load(any(), any(), any()))
        .thenAnswer(
            call -> {
              Collection<UUID> ids = call.getArgument(1);
              List<PlacedVm> all = new ArrayList<>(stored);
              picks.rows.forEach(
                  (vm, row) ->
                      all.add(
                          new PlacedVm(
                              vm,
                              row.nodeId(),
                              row.memoryMb(),
                              1,
                              group == null ? null : group.id(),
                              List.of())));
              return new ClusterState(
                  known.stream()
                      .filter(node -> ids.contains(node.getId()))
                      .map(NodePlacementTest::state)
                      .toList(),
                  all,
                  List.of(),
                  Set.of(),
                  false);
            });
  }

  private static NodeState state(NodeEntity node) {
    return new NodeState(
        node.getId(),
        node.getName(),
        node.isActive(),
        node.getMemMb(),
        8,
        null,
        null,
        null,
        null,
        0,
        0,
        0);
  }

  private static PlacedVm placed(NodeEntity node, long memoryMb) {
    return new PlacedVm(UUID.randomUUID(), node.getId(), memoryMb, 1, null, List.of());
  }

  private String chosen(UUID vmId) {
    return chosen(vmId, nodes);
  }

  private String chosen(UUID vmId, List<NodeEntity> candidates) {
    known = candidates;
    return placement.choose(UUID.randomUUID(), vmId, candidates).getName();
  }

  @Test
  void takesTheNodeWithTheMostMemoryLeft() {
    stored.addAll(List.of(placed(first, 8 * GIB), placed(second, 2 * GIB), placed(third, 6 * GIB)));

    assertEquals("pve2", chosen(UUID.randomUUID()));
  }

  @Test
  void aRuleThatNoNodeMeetsLeavesNoPick() {
    group = new GroupRule(UUID.randomUUID(), "db", GroupRule.Kind.APART, Strength.REQUIRED);
    IntStream.range(0, 3).forEach(i -> chosen(UUID.randomUUID()));

    assertThrows(NoNodeFitsException.class, () -> chosen(UUID.randomUUID()));
    assertEquals(3, picks.rows.size());
  }

  @Test
  void vmsStillBeingBuiltAreSpreadAsWell() {
    List<String> picks = IntStream.range(0, 6).mapToObj(i -> chosen(UUID.randomUUID())).toList();

    assertEquals(List.of("pve1", "pve2", "pve3", "pve1", "pve2", "pve3"), picks);
  }

  @Test
  void aFailedVmFreesItsPick() {
    UUID failed = UUID.randomUUID();
    assertEquals("pve1", chosen(failed));
    settled.add(failed);

    assertEquals("pve1", chosen(UUID.randomUUID()));
  }

  @Test
  void aRetriedCreationKeepsItsNode() {
    UUID retried = UUID.randomUUID();
    assertEquals("pve1", chosen(retried));
    stored.add(placed(first, 32 * GIB));

    assertEquals("pve1", chosen(retried));
  }

  @Test
  void aRetriedCreationLeavesANodeThatWentDown() {
    UUID retried = UUID.randomUUID();
    assertEquals("pve1", chosen(retried));
    first.setStatus(Node.StatusEnum.DOWN);

    assertEquals("pve2", chosen(retried));
  }

  @Test
  void aNodeThatIsDownGetsNothing() {
    NodeEntity down = node("pve0", 512 * GIB, Node.StatusEnum.DOWN);

    assertEquals("pve1", chosen(UUID.randomUUID(), List.of(down, first)));
  }

  @Test
  void withNoReadyNodeItStillPicksOne() {
    NodeEntity down = node("pve0", 64 * GIB, Node.StatusEnum.DOWN);

    assertEquals("pve0", chosen(UUID.randomUUID(), List.of(down)));
  }
}
