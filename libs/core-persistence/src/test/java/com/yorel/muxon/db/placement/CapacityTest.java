/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.db.placement;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.Refusal.Broken;
import com.yorel.muxon.db.placement.Refusal.Rule;
import com.yorel.muxon.providers.VmTuning;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CapacityTest {

  private static final long GIB = 1024;
  private static final UUID A = UUID.randomUUID();
  private static final UUID B = UUID.randomUUID();

  private final List<PlacedVm> vms = new ArrayList<>();
  private List<NodeState> nodes = List.of(node("pve1", 100, 32));
  private CapacityRules rules = rules(1.0, null, 0);

  // Building blocks

  private static NodeState node(String name, long memoryGib, int cpus) {
    return node(name, memoryGib, cpus, 0);
  }

  private static NodeState node(String name, long memoryGib, int cpus, long otherGib) {
    return new NodeState(
        UUID.randomUUID(),
        name,
        true,
        memoryGib * GIB,
        cpus,
        null,
        null,
        null,
        null,
        otherGib > 0 ? 1 : 0,
        otherGib > 0 ? 2 : 0,
        otherGib * GIB);
  }

  /** Servers keep nothing for themselves here, which makes the numbers readable. */
  private static CapacityRules rules(
      Double memoryRatio, Double cpuRatio, int spare, GrantShare... shares) {
    return new CapacityRules(memoryRatio, cpuRatio, spare, 0L, Arrays.asList(shares));
  }

  private static GrantShare share(UUID grant, int percent, long cpus, long memoryGib) {
    return new GrantShare(grant, percent, percent, cpus, memoryGib * GIB);
  }

  private static GrantShare memoryShare(UUID grant, int percent, long memoryGib) {
    return new GrantShare(grant, 0, percent, null, memoryGib * GIB);
  }

  private static PlacementRequest vm(UUID grant, long memoryMb, int cpus, Guarantee guarantee) {
    return new PlacementRequest(
        UUID.randomUUID(),
        "web",
        memoryMb,
        cpus,
        new VmTraits("linux", UUID.randomUUID(), null, Set.of()),
        null,
        null,
        List.of(),
        Set.of(),
        grant,
        guarantee);
  }

  private static PlacementRequest plain(long memoryMb) {
    return vm(B, memoryMb, 1, Guarantee.NONE);
  }

  private static Guarantee memory(long gib) {
    return new Guarantee(0, gib * GIB);
  }

  private void put(UUID grant, long memoryGib, int cpus, Guarantee guarantee) {
    put(nodes.getFirst(), grant, memoryGib, cpus, guarantee);
  }

  private void put(NodeState on, UUID grant, long memoryGib, int cpus, Guarantee guarantee) {
    vms.add(
        new PlacedVm(
            UUID.randomUUID(), on.id(), memoryGib * GIB, cpus, null, List.of(), grant, guarantee));
  }

  private ClusterState cluster() {
    return new ClusterState(nodes, List.copyOf(vms), List.of(), Set.of(), false, rules);
  }

  private Capacity capacity() {
    return new Capacity(cluster());
  }

  private void fits(PlacementRequest vm) {
    assertDoesNotThrow(() -> NodeChoice.choose(cluster(), vm));
  }

  private void refused(Rule rule, PlacementRequest vm) {
    NoNodeFitsException refused =
        assertThrows(NoNodeFitsException.class, () -> NodeChoice.choose(cluster(), vm));
    assertEquals(List.of(new Broken(rule, null)), refused.refusal().rules());
    assertFalse(refused.refusal().textForTenant().contains("pve"));
  }

  // Memory of a server

  @Test
  void aServerCanBeFilledExactly() {
    put(B, 90, 1, Guarantee.NONE);

    fits(plain(10 * GIB));
    refused(Rule.MEMORY, plain(10 * GIB + 1));
  }

  @Test
  void withoutARatioNothingIsRefused() {
    rules = CapacityRules.NONE;
    put(B, 500, 500, Guarantee.NONE);

    fits(plain(500 * GIB));
  }

  @Test
  void aRatioAllowsMore() {
    rules = rules(1.2, null, 0);
    put(B, 100, 1, Guarantee.NONE);

    fits(plain(20 * GIB));
    refused(Rule.MEMORY, plain(20 * GIB + 1));
  }

  @Test
  void aServerKeepsMemoryForItself() {
    CapacityRules byDefault = new CapacityRules(1.0, null, 0, null, List.of());
    assertEquals(128 * GIB * 95 / 100, byDefault.usableMemoryMb(node("a", 128, 1)), 1);
    assertEquals(14 * GIB, byDefault.usableMemoryMb(node("a", 16, 1)));
    assertEquals(0, byDefault.usableMemoryMb(node("a", 1, 1)));

    rules = new CapacityRules(1.0, null, 0, 10 * GIB, List.of());
    fits(plain(90 * GIB));
    refused(Rule.MEMORY, plain(90 * GIB + 1));
  }

  @Test
  void vmsThatMuxonDoesNotManageCount() {
    nodes = List.of(node("pve1", 100, 32, 60));

    fits(plain(40 * GIB));
    refused(Rule.MEMORY, plain(40 * GIB + 1));
  }

  @Test
  void aServerWhoseMemoryIsNotKnownIsNotUsed() {
    nodes = List.of(node("new", 0, 0), node("pve1", 100, 32));
    assertEquals(nodes.get(1).id(), NodeChoice.choose(cluster(), plain(GIB)).nodeId());

    nodes = List.of(node("new", 0, 0));
    refused(Rule.MEMORY, plain(GIB));
  }

  @Test
  void vmsThatAreCreatedTogetherAreCountedTogether() {
    nodes = List.of(node("pve1", 100, 32), node("pve2", 50, 32));
    List<PlacementRequest> three = List.of(plain(50 * GIB), plain(50 * GIB), plain(50 * GIB));

    assertDoesNotThrow(() -> NodeChoice.check(cluster(), three));
    put(B, 1, 1, Guarantee.NONE);
    assertThrows(NoNodeFitsException.class, () -> NodeChoice.check(cluster(), three));
  }

  // CPUs of a server

  @Test
  void theCpuRatioLimitsVirtualCpus() {
    rules = rules(null, 4.0, 0);
    put(B, 1, 126, Guarantee.NONE);

    fits(vm(B, GIB, 2, Guarantee.NONE));
    refused(Rule.CPU, vm(B, GIB, 4, Guarantee.NONE));
  }

  // Changes of a VM

  private void grows(PlacementRequest from, PlacementRequest to) {
    NodeChoice.checkGrowth(cluster(), nodes.getFirst().id(), from, to);
  }

  @Test
  void onlyWhatGrowsIsChecked() {
    rules = rules(1.0, 1.0, 0);
    put(B, 120, 64, Guarantee.NONE);
    PlacementRequest now = vm(B, 20 * GIB, 8, Guarantee.NONE);

    assertDoesNotThrow(() -> grows(now, now.withSize(10 * GIB, 8, Guarantee.NONE)));
    assertDoesNotThrow(() -> grows(now, now.withSize(20 * GIB, 4, Guarantee.NONE)));
    NoNodeFitsException refused =
        assertThrows(
            NoNodeFitsException.class,
            () -> grows(now, now.withSize(20 * GIB + 1, 4, Guarantee.NONE)));
    assertEquals(List.of(new Broken(Rule.MEMORY, null)), refused.refusal().rules());
  }

  @Test
  void aVmOnAServerThatIsGoneIsNotChecked() {
    PlacementRequest now = plain(GIB);

    assertDoesNotThrow(
        () ->
            NodeChoice.checkGrowth(
                cluster(), UUID.randomUUID(), now, now.withSize(900 * GIB, 1, Guarantee.NONE)));
  }

  // Spare servers

  @Test
  void theLargestServersAreSpare() {
    nodes = List.of(node("a", 100, 8), node("b", 200, 8), node("c", 100, 32));
    rules = rules(1.0, 1.0, 1);

    assertEquals(new Guarantee(16, 200 * GIB), capacity().guaranteeable());
    put(nodes.get(1), B, 200, 1, Guarantee.NONE);
    refused(Rule.CAPACITY, plain(GIB));
  }

  // Guarantees

  @Test
  void unusedGuaranteesStayFree() {
    nodes = List.of(node("a", 100, 8), node("b", 100, 8));
    rules = rules(1.0, null, 0, memoryShare(A, 100, 100), memoryShare(B, 0, 200));
    put(nodes.getFirst(), B, 60, 1, Guarantee.NONE);
    put(nodes.getLast(), B, 40, 1, Guarantee.NONE);

    refused(Rule.CAPACITY, plain(GIB));
    fits(vm(A, 32 * GIB, 1, memory(32)));
  }

  @Test
  void aTenantBeyondItsGuaranteeCompetesWithOthers() {
    rules = rules(1.0, null, 0, memoryShare(A, 50, 80));
    put(A, 40, 1, memory(40));
    put(B, 50, 1, Guarantee.NONE);

    fits(vm(A, 10 * GIB, 1, Guarantee.NONE));
    refused(Rule.MEMORY, vm(A, 11 * GIB, 1, Guarantee.NONE));
  }

  @Test
  void unusedGuaranteedCpusStayFreeUnderARatio() {
    nodes = List.of(node("a", 100, 8), node("b", 100, 8));
    rules = rules(null, 1.0, 0, new GrantShare(A, 100, 0, 8L, null));
    put(nodes.getFirst(), B, 1, 7, Guarantee.NONE);

    fits(vm(B, GIB, 1, Guarantee.NONE));
    refused(Rule.CAPACITY, vm(B, GIB, 2, Guarantee.NONE));
  }

  @Test
  void guaranteedCpusAreRealOnes() {
    rules = rules(null, null, 0, share(A, 100, 64, 10));
    put(A, 1, 30, new Guarantee(30, 0));

    fits(vm(A, GIB, 2, new Guarantee(2, 0)));
    fits(vm(A, GIB, 8, Guarantee.NONE));
    refused(Rule.GUARANTEE, vm(A, GIB, 3, new Guarantee(3, 0)));
  }

  @Test
  void memoryThatCannotBeTakenBackFitsTheServer() {
    rules = rules(2.0, null, 0, memoryShare(A, 50, 100));
    put(A, 80, 1, memory(80));

    // Half of it may be needed, which is exactly what is left.
    fits(vm(B, 40 * GIB, 1, Guarantee.NONE));
    refused(Rule.GUARANTEE, vm(B, 42 * GIB, 1, Guarantee.NONE));
    refused(Rule.GUARANTEE, vm(A, 30 * GIB, 1, memory(21)));
  }

  @Test
  void aVmWithADeviceKeepsAllItsMemory() {
    assertEquals(10, Capacity.leastMemoryMb(10, Guarantee.NONE, true));
    assertEquals(5, Capacity.leastMemoryMb(10, new Guarantee(0, 3), false));
    assertEquals(7, Capacity.leastMemoryMb(10, new Guarantee(0, 7), false));

    rules = rules(2.0, null, 0, memoryShare(A, 1, 100));
    vms.add(
        new PlacedVm(
            UUID.randomUUID(),
            nodes.getFirst().id(),
            99 * GIB,
            1,
            null,
            List.of(new HeldDevice(UUID.randomUUID(), "gpu", null)),
            B,
            Guarantee.NONE));
    fits(plain(2 * GIB));
    refused(Rule.GUARANTEE, plain(3 * GIB));
  }

  @Test
  void aTenantHoldsTheLargerOfItsShareAndItsVms() {
    nodes = List.of(node("a", 100, 32, 10));
    rules = rules(1.0, null, 0, memoryShare(A, 50, 100), memoryShare(B, 10, 100));
    put(A, 60, 1, memory(20));
    put(B, 30, 1, memory(30));

    assertEquals(memory(80), capacity().guaranteed());
    assertEquals(90 * GIB, capacity().guaranteeable().memoryMb());
    assertEquals(Guarantee.NONE, capacity().missing());

    rules = rules(1.0, null, 0, memoryShare(A, 70, 100), memoryShare(B, 10, 100));
    assertEquals(memory(10), capacity().missing());
  }

  // Amounts

  @Test
  void theGuaranteeOfAVm() {
    GrantShare half = share(A, 50, 10, 10);
    var json = JsonMapper.builder().build();

    assertEquals(new Guarantee(1.5, 512), Guarantee.of(half, 3, 1025, null));
    assertEquals(
        new Guarantee(3, 0),
        Guarantee.of(
            half, 3, 1024, json.readTree("{\"guaranteedCpus\":8,\"guaranteedMemoryMb\":0}")));
    assertEquals(
        new Guarantee(1, 100),
        Guarantee.of(half, 2, 1024, json.readTree("{\"guaranteedMemoryMb\":100}")));
  }

  @Test
  void theShareOfATenant() {
    assertEquals(new Guarantee(5, 5 * GIB), share(A, 50, 10, 10).amount());
    assertEquals(Guarantee.NONE, new GrantShare(A, 50, 50, null, null).amount());
    assertEquals(new Guarantee(10, 10 * GIB), share(A, 100, 10, 10).amount());
    assertEquals(Guarantee.NONE, share(A, 0, 10, 10).amount());
  }

  // What the hypervisor is told

  @Test
  void weightsFollowTheGuarantees() {
    CapacityRules cpus = rules(null, null, 0, share(A, 50, 10, 10));

    assertEquals(new VmTuning(404, null), cpus.tuning(new Guarantee(4, 0), 4, GIB, true));
    assertEquals(new VmTuning(4, null), cpus.tuning(Guarantee.NONE, 4, GIB, true));
    assertEquals(new VmTuning(52, null), cpus.tuning(new Guarantee(0.5, 0), 2, GIB, true));
    assertEquals(new VmTuning(10_000, null), cpus.tuning(new Guarantee(128, 0), 128, GIB, true));
  }

  // Moves

  private List<Rule> againstMove(PlacementRequest vm) {
    MoveRequest move = new MoveRequest(vm, nodes.getFirst().id(), null, Map.of());
    return NodeChoice.targets(cluster(), move).getFirst().against().stream()
        .map(Broken::rule)
        .toList();
  }

  @Test
  void aMoveFollowsTheLimitsOfTheOtherServer() {
    nodes = List.of(node("a", 100, 8), node("b", 100, 8));
    put(nodes.get(1), B, 90, 7, new Guarantee(7, 0));

    assertEquals(List.of(), againstMove(plain(10 * GIB)));
    assertEquals(List.of(Rule.MEMORY), againstMove(plain(11 * GIB)));

    rules = rules(1.0, 1.0, 0);
    assertEquals(List.of(Rule.CPU), againstMove(vm(B, GIB, 2, Guarantee.NONE)));

    rules = rules(null, null, 0, share(A, 50, 8, 10));
    assertEquals(List.of(Rule.GUARANTEE), againstMove(vm(A, GIB, 2, new Guarantee(2, 0))));
  }

  @Test
  void aMoveKeepsWhatTheOtherServerNeedsForItselfFree() {
    nodes = List.of(node("a", 100, 8), node("b", 100, 8));
    rules = new CapacityRules(1.0, null, 0, 10 * GIB, List.of());

    assertEquals(List.of(), againstMove(plain(90 * GIB)));
    assertEquals(List.of(Rule.MEMORY), againstMove(plain(91 * GIB)));
  }

  @Test
  void aMoveIsNotRefusedBecauseTheDatacenterIsOverItsLimits() {
    nodes = List.of(node("a", 100, 8), node("b", 100, 8));
    put(nodes.getFirst(), B, 100, 1, Guarantee.NONE);
    rules = rules(1.0, null, 1);

    refused(Rule.CAPACITY, plain(GIB));
    assertEquals(List.of(), againstMove(plain(GIB)));
  }

  @Test
  void aVmOnItsWayIsGivenOutOnceAndFillsBothServers() {
    nodes = List.of(node("a", 100, 8), node("b", 100, 8));
    rules = rules(1.0, null, 0, memoryShare(A, 100, 60));
    PlacementRequest moving = vm(A, 60 * GIB, 4, memory(60));
    for (NodeState node : nodes) {
      vms.add(
          new PlacedVm(
              moving.vmId(), node.id(), 60 * GIB, 4, null, List.of(), A, moving.guarantee()));
    }

    assertEquals(new Capacity.Amount(60 * GIB, 4), capacity().given());
    assertEquals(memory(60), capacity().usedBy(A));
    fits(plain(40 * GIB));
    refused(Rule.MEMORY, plain(41 * GIB));
  }

  @Test
  void memoryIsOnlyReclaimedAboveTheRatioOfOne() {
    GrantShare half = memoryShare(A, 50, 10);

    assertEquals(
        new VmTuning(null, 768L),
        rules(1.5, null, 0, half).tuning(new Guarantee(0, 768), 1, GIB, true));
    assertEquals(
        new VmTuning(null, 512L), rules(1.5, null, 0, half).tuning(Guarantee.NONE, 1, GIB, true));
    assertEquals(VmTuning.DEFAULT, rules(1.5, null, 0, half).tuning(Guarantee.NONE, 1, GIB, false));
    assertEquals(VmTuning.DEFAULT, rules(1.0, null, 0, half).tuning(memory(1), 1, GIB, true));
    assertEquals(VmTuning.DEFAULT, CapacityRules.NONE.tuning(Guarantee.NONE, 1, GIB, true));
  }
}
