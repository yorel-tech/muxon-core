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
package com.yorel.muxon.db.placement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.db.placement.GroupRule.Kind;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PolicyRule.Effect;
import com.yorel.muxon.db.placement.Refusal.Broken;
import com.yorel.muxon.db.placement.Refusal.Rule;
import com.yorel.muxon.providers.usage.NodeDevices;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class NodeChoiceTest {

  private static final long GIB = 1024;
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID GPU_TYPE = UUID.randomUUID();
  private static final String GPU = "l40s";
  private static final UUID HOST_GROUP = UUID.randomUUID();

  private final NodeState pve1 = node("pve1");
  private final NodeState pve2 = node("pve2");
  private final NodeState pve3 = node("pve3");
  private List<NodeState> nodes = List.of(pve1, pve2, pve3);
  private final List<PlacedVm> vms = new ArrayList<>();
  private final List<PolicyRule> policies = new ArrayList<>();
  private boolean recordsAddresses;

  // Building blocks

  private static NodeState node(String name) {
    return node(name, true, 64 * GIB, List.of("aes", "avx2"), List.of());
  }

  private static NodeState node(
      String name, boolean ready, long memoryMb, List<String> flags, List<NodeDevices> devices) {
    return new NodeState(
        UUID.randomUUID(),
        name,
        ready,
        memoryMb,
        16,
        "INTEL",
        flags,
        List.of("local", "local-lvm"),
        devices,
        0,
        0,
        0);
  }

  private static NodeState withGpus(String name, String... addresses) {
    return node(
        name,
        true,
        64 * GIB,
        List.of("aes"),
        List.of(new NodeDevices(GPU, "NVIDIA L40S", List.of(addresses))));
  }

  private static NodeState withOthers(String name, int guests, int vcpus, long memoryMb) {
    return new NodeState(
        UUID.randomUUID(),
        name,
        true,
        64 * GIB,
        16,
        "AMD",
        null,
        null,
        null,
        guests,
        vcpus,
        memoryMb);
  }

  private static PlacementRequest vm(
      long memoryMb, int cpus, String os, GroupRule group, CpuNeed cpu, int gpus) {
    return new PlacementRequest(
        UUID.randomUUID(),
        "web",
        memoryMb,
        cpus,
        new VmTraits(os, TENANT, null, gpus > 0 ? Set.of(GPU_TYPE) : Set.of()),
        group,
        cpu,
        gpus > 0 ? List.of(new DeviceNeed(GPU_TYPE, "gpu", List.of(GPU), gpus)) : List.of(),
        Set.of("local-lvm"));
  }

  private static PlacementRequest plain() {
    return vm(4 * GIB, 2, "linux", null, null, 0);
  }

  private static PlacementRequest in(GroupRule group) {
    return vm(4 * GIB, 2, "linux", group, null, 0);
  }

  private static PlacementRequest gpus(int count) {
    return vm(4 * GIB, 2, "linux", null, null, count);
  }

  private static GroupRule group(Kind kind, Strength strength) {
    return new GroupRule(UUID.randomUUID(), "db", kind, strength);
  }

  private static PolicyRule policy(
      Effect effect, Strength strength, boolean exclusive, Set<String> os, NodeState... on) {
    return new PolicyRule(
        UUID.randomUUID(),
        "windows-hosts",
        HOST_GROUP,
        Set.copyOf(java.util.Arrays.stream(on).map(NodeState::id).toList()),
        effect,
        strength,
        exclusive,
        os,
        Set.of(),
        Set.of(),
        Set.of());
  }

  private ClusterState cluster() {
    return new ClusterState(nodes, List.copyOf(vms), policies, Set.of(GPU), recordsAddresses);
  }

  private String place(PlacementRequest vm) {
    PlacedVm placed = NodeChoice.choose(cluster(), vm);
    vms.add(placed);
    return nodes.stream()
        .filter(node -> node.id().equals(placed.nodeId()))
        .findFirst()
        .orElseThrow()
        .name();
  }

  private void put(NodeState node, long memoryMb, int cpus) {
    vms.add(new PlacedVm(UUID.randomUUID(), node.id(), memoryMb, cpus, null, List.of()));
  }

  private Refusal refusalOf(PlacementRequest vm) {
    return assertThrows(NoNodeFitsException.class, () -> NodeChoice.choose(cluster(), vm))
        .refusal();
  }

  // Spreading

  @Test
  void equalVmsAreSpread() {
    assertEquals(
        List.of("pve1", "pve2", "pve3", "pve1", "pve2", "pve3"),
        IntStream.range(0, 6).mapToObj(i -> place(plain())).toList());
  }

  @Test
  void theNodeWithTheMostMemoryLeftIsTaken() {
    put(pve1, 32 * GIB, 1);
    put(pve2, 8 * GIB, 8);
    put(pve3, 16 * GIB, 1);

    assertEquals("pve2", place(plain()));
  }

  @Test
  void withAboutTheSameMemoryLeftTheVcpusDecide() {
    put(pve1, 4 * GIB, 16);
    put(pve2, 5 * GIB, 2);
    put(pve3, 4 * GIB, 8);

    assertEquals("pve2", place(plain()));
  }

  @Test
  void guestsThatMuxonDoesNotManageCount() {
    NodeState busy = withOthers("a", 3, 12, 40 * GIB);
    NodeState idle = withOthers("b", 1, 1, 2 * GIB);
    nodes = List.of(busy, idle);

    assertEquals("b", place(plain()));
  }

  @Test
  void memoryCanBeOvercommitted() {
    nodes = List.of(pve1);
    put(pve1, 64 * GIB, 1);

    assertEquals("pve1", place(plain()));
  }

  // Moves

  private PlacedVm move(MoveRequest move, NodeState wanted, boolean orAnother) {
    return NodeChoice.chooseForMove(
        cluster(), move, wanted == null ? null : wanted.id(), orAnother);
  }

  private static MoveRequest from(NodeState node, PlacementRequest vm) {
    return new MoveRequest(vm, node.id(), null, Map.of());
  }

  private List<Rule> against(NodeState node, MoveRequest move) {
    return NodeChoice.targets(cluster(), move).stream()
        .filter(target -> target.node().equals(node))
        .findFirst()
        .orElseThrow()
        .against()
        .stream()
        .map(Broken::rule)
        .toList();
  }

  @Test
  void aVmMovesToTheBestOtherNode() {
    put(pve2, 8 * GIB, 2);

    assertEquals(pve3.id(), move(from(pve1, plain()), null, false).nodeId());
    assertEquals(
        List.of(pve2, pve3),
        NodeChoice.targets(cluster(), from(pve1, plain())).stream()
            .map(NodeChoice.MoveTarget::node)
            .toList());
  }

  @Test
  void aMoveNeedsRoomForTheWholeMemoryAndAReadyNode() {
    put(pve2, 62 * GIB, 2);
    NodeState down = node("down", false, 512 * GIB, null, null);
    nodes = List.of(pve1, pve2, down);

    assertEquals(List.of(Rule.MEMORY), against(pve2, from(pve1, plain())));
    assertEquals(List.of(Rule.NOT_READY), against(down, from(pve1, plain())));
    assertThrows(NoNodeFitsException.class, () -> move(from(pve1, plain()), null, false));
  }

  @Test
  void aVmThatSeesTheCpuOfItsNodeNeedsTheSameOneWhileItRuns() {
    NodeState same = node("same", true, 64 * GIB, List.of("sse", "aes"), null);
    NodeState newer = node("newer", true, 64 * GIB, List.of("aes", "sse", "avx512f"), null);
    NodeState unknown = node("unknown", true, 64 * GIB, null, null);
    nodes = List.of(same, newer, unknown);
    MoveRequest move =
        new MoveRequest(
            plain(),
            UUID.randomUUID(),
            new MoveRequest.HostCpu("INTEL", List.of("aes", "sse")),
            Map.of());

    assertEquals(same.id(), move(move, null, false).nodeId());
    assertEquals(List.of(Rule.SAME_CPU), against(newer, move));
    assertEquals(List.of(Rule.SAME_CPU), against(unknown, move));
  }

  @Test
  void whatTheHypervisorObjectsToIsARefusalToo() {
    nodes = List.of(pve1, pve2);
    MoveRequest move = from(pve1, plain()).with(Map.of(pve2.id(), List.of("no storage nfs")));

    NoNodeFitsException refused =
        assertThrows(NoNodeFitsException.class, () -> move(move, null, false));

    assertEquals(List.of("no storage nfs"), refused.refusal().details().get("pve2"));
    assertFalse(refused.refusal().textForTenant().contains("nfs"));
  }

  @Test
  void theWantedNodeIsTakenOrNoneUnlessAnotherIsFineToo() {
    put(pve2, 30 * GIB, 2);
    assertEquals(pve2.id(), move(from(pve1, plain()), pve2, false).nodeId());

    put(pve2, 33 * GIB, 2);
    Refusal refusal =
        assertThrows(NoNodeFitsException.class, () -> move(from(pve1, plain()), pve2, false))
            .refusal();
    assertEquals(Set.of("pve2"), refusal.byNode().keySet());
    assertEquals(pve3.id(), move(from(pve1, plain()), pve2, true).nodeId());
  }

  @Test
  void aBrokenPreferenceIsShownButDoesNotForbidTheNode() {
    GroupRule apart = group(Kind.APART, Strength.PREFERRED);
    vms.add(new PlacedVm(UUID.randomUUID(), pve2.id(), GIB, 1, apart.id(), List.of()));

    NodeChoice.MoveTarget target =
        NodeChoice.targets(cluster(), from(pve1, in(apart))).stream()
            .filter(found -> found.node().equals(pve2))
            .findFirst()
            .orElseThrow();

    assertEquals(List.of(), target.against());
    assertEquals(List.of("db"), target.preferences().stream().map(Broken::name).toList());
    assertEquals(pve3.id(), move(from(pve1, in(apart)), null, false).nodeId());
  }

  // Readiness and storage

  @Test
  void nodesThatAreDownAreLeftOut() {
    nodes = List.of(node("down", false, 512 * GIB, null, null), pve2);

    assertEquals("pve2", place(plain()));
  }

  @Test
  void withNoNodeReadyOneIsStillTaken() {
    nodes = List.of(node("down", false, 64 * GIB, null, null));

    assertEquals("down", place(plain()));
  }

  @Test
  void aNodeWithoutTheStorageIsLeftOut() {
    NodeState other =
        new NodeState(
            UUID.randomUUID(), "a", true, 512 * GIB, 16, null, null, List.of("nfs"), null, 0, 0, 0);
    nodes = List.of(other, pve2);
    assertEquals("pve2", place(plain()));

    nodes = List.of(other);
    Refusal refusal = refusalOf(plain());
    assertEquals(
        "No server can run the VM \"web\": no server has the storage that its disks and image"
            + " need.",
        refusal.textForTenant());
    assertTrue(refusal.textForAdministrator().endsWith(" Servers: a (no storage local-lvm)."));
  }

  // Groups

  @Test
  void aRequiredGroupKeepsItsVmsApart() {
    GroupRule group = group(Kind.APART, Strength.REQUIRED);
    Set<String> used = Set.of(place(in(group)), place(in(group)), place(in(group)));

    assertEquals(3, used.size());
    Refusal refusal = refusalOf(in(group));
    assertEquals(List.of(new Refusal.Broken(Refusal.Rule.PLACEMENT_GROUP, "db")), refusal.rules());
    assertFalse(refusal.textForTenant().contains("pve"));
  }

  @Test
  void aPreferredGroupGivesWay() {
    GroupRule group = group(Kind.APART, Strength.PREFERRED);
    put(pve2, 40 * GIB, 8);
    put(pve3, 48 * GIB, 8);

    assertEquals(
        List.of("pve1", "pve2", "pve3", "pve1"),
        IntStream.range(0, 4).mapToObj(i -> place(in(group))).toList());
  }

  @Test
  void aGroupTogetherStaysOnOneNode() {
    GroupRule group = group(Kind.TOGETHER, Strength.REQUIRED);

    assertEquals(
        Set.of("pve1"), Set.copyOf(IntStream.range(0, 4).mapToObj(i -> place(in(group))).toList()));
  }

  @Test
  void otherVmsAreNotKeptApart() {
    place(in(group(Kind.APART, Strength.REQUIRED)));
    nodes = List.of(pve1);

    assertEquals("pve1", place(in(group(Kind.APART, Strength.REQUIRED))));
  }

  // CPU types

  @Test
  void aCpuTypeNeedsItsFlagsAndVendor() {
    nodes = List.of(node("old", true, 512 * GIB, List.of("aes"), null), pve2);

    assertEquals("pve2", place(vm(GIB, 1, null, null, cpu(Set.of("AVX2"), null), 0)));
    Refusal amd = refusalOf(vm(GIB, 1, null, null, cpu(Set.of(), "AMD"), 0));
    assertEquals(
        "No server can run the VM \"web\": no server fits the CPU type \"v3\".",
        amd.textForTenant());
  }

  @Test
  void aNodeWhoseCpuIsNotKnownDoesNotFit() {
    nodes = List.of(withOthers("a", 0, 0, 0));

    refusalOf(vm(GIB, 1, null, null, cpu(Set.of("aes"), null), 0));
    assertEquals("a", place(vm(GIB, 1, null, null, cpu(Set.of(), null), 0)));
  }

  private static CpuNeed cpu(Set<String> flags, String vendor) {
    return new CpuNeed("v3", "x86-64-v3", flags, vendor);
  }

  // Devices

  @Test
  void aDeviceIsGivenToOneVm() {
    nodes = List.of(pve1, withGpus("gpu1", "0000:41:00"), withGpus("gpu2", "0000:41:00"));

    assertEquals("gpu1", place(gpus(1)));
    assertEquals("gpu2", place(gpus(1)));
    assertEquals(
        "No server can run the VM \"web\": no server has enough free devices of the type"
            + " \"gpu\".",
        refusalOf(gpus(1)).textForTenant());
  }

  @Test
  void allDevicesOfAVmAreOnOneNode() {
    nodes = List.of(withGpus("gpu1", "0000:41:00"), withGpus("gpu2", "0000:41:00", "0000:42:00"));

    assertEquals("gpu2", place(gpus(2)));
    refusalOf(gpus(2));
  }

  @Test
  void devicesThatOtherGuestsUseAreNotFree() {
    NodeDevices taken =
        new NodeDevices(GPU, "", List.of("0000:41:00", "0000:42:00"), 1, List.of("0000:41:00"));
    nodes = List.of(node("gpu1", true, 64 * GIB, null, List.of(taken)));
    recordsAddresses = true;

    PlacedVm placed = NodeChoice.choose(cluster(), gpus(1));
    assertEquals(List.of(new HeldDevice(GPU_TYPE, GPU, "0000:42:00")), placed.devices());
    vms.add(placed);
    refusalOf(gpus(1));
  }

  @Test
  void proxmoxPicksTheVeryDevice() {
    nodes = List.of(withGpus("gpu1", "0000:41:00"));

    assertEquals(
        List.of(new HeldDevice(GPU_TYPE, GPU, null)),
        NodeChoice.choose(cluster(), gpus(1)).devices());
  }

  // USB

  private static final UUID DONGLE_TYPE = UUID.randomUUID();

  private static DeviceNeed dongles(int count) {
    return new DeviceNeed(DONGLE_TYPE, "dongle", List.of("usb:a", "usb:b"), count);
  }

  private static PlacementRequest withDongles(int count) {
    return plain().with(dongles(count));
  }

  private static NodeDevices dongle(String mapping, String... addresses) {
    return new NodeDevices("usb:" + mapping, null, List.of(addresses));
  }

  private static NodeState withDevices(String name, NodeDevices... devices) {
    return node(name, true, 64 * GIB, List.of("aes"), List.of(devices));
  }

  private PlacedVm holding(NodeState node, HeldDevice... devices) {
    PlacedVm vm = new PlacedVm(UUID.randomUUID(), node.id(), 4 * GIB, 2, null, List.of(devices));
    vms.add(vm);
    return vm;
  }

  @Test
  void aTypeTakesTheFreeMappingsOfAServer() {
    NodeState one = withDevices("pve1", dongle("a", "1-1/0529:0001"));
    NodeState two = withDevices("pve2", dongle("a", "1-1/0529:0001"), dongle("b", "1-2/0529:0001"));
    nodes = List.of(one, two);

    PlacedVm both = NodeChoice.choose(cluster(), withDongles(2));
    assertEquals(two.id(), both.nodeId());
    assertEquals(
        List.of(
            new HeldDevice(DONGLE_TYPE, "usb:a", null), new HeldDevice(DONGLE_TYPE, "usb:b", null)),
        both.devices());

    holding(two, new HeldDevice(DONGLE_TYPE, "usb:a", null));
    holding(one, new HeldDevice(DONGLE_TYPE, "usb:a", null));
    assertEquals(
        List.of(new HeldDevice(DONGLE_TYPE, "usb:b", null)),
        NodeChoice.choose(cluster(), withDongles(1)).devices());
  }

  @Test
  void anUnpluggedDeviceIsNotFreeAndTakesNoOtherPlace() {
    recordsAddresses = true;
    NodeState server = withDevices("kvm1", dongle("a", "1-2"));
    nodes = List.of(server);
    HeldDevice unplugged = new HeldDevice(DONGLE_TYPE, "usb:a", "1-1");
    holding(server, unplugged);

    assertTrue(NodeChoice.isMissing(server, unplugged));
    assertEquals(
        List.of(new HeldDevice(DONGLE_TYPE, "usb:a", "1-2")),
        NodeChoice.choose(cluster(), withDongles(1)).devices());
    assertThrows(NoNodeFitsException.class, () -> NodeChoice.choose(cluster(), withDongles(2)));

    nodes = List.of(withDevices("kvm1", dongle("a")));
    assertThrows(NoNodeFitsException.class, () -> NodeChoice.choose(cluster(), withDongles(1)));
  }

  @Test
  void usbDevicesNeitherLockMemoryNorKeepServersEmpty() {
    NodeState full =
        new NodeState(
            UUID.randomUUID(),
            "pve1",
            true,
            64 * GIB,
            16,
            "AMD",
            null,
            null,
            List.of(dongle("a", "1-1/0529:0001")),
            3,
            3,
            63 * GIB);
    nodes = List.of(full);
    assertEquals(full.id(), NodeChoice.choose(cluster(), withDongles(1)).nodeId());

    nodes = List.of(withDevices("pve1", dongle("a", "1-1/0529:0001")), pve2);
    assertEquals(nodes.getFirst().id(), NodeChoice.choose(cluster(), plain()).nodeId());
  }

  // A device for a VM that is there already

  private static DeviceNeed gpu() {
    return new DeviceNeed(GPU_TYPE, "gpu", List.of(GPU), 1);
  }

  private PlacementRequest existing(NodeState node, HeldDevice... devices) {
    PlacementRequest vm = plain();
    vms.add(new PlacedVm(vm.vmId(), node.id(), vm.memoryMb(), vm.cpus(), null, List.of(devices)));
    return vm;
  }

  @Test
  void anAddedDeviceComesFromTheServerOfTheVm() {
    nodes = List.of(withGpus("pve1", "0000:41:00", "0000:42:00"), pve2);
    recordsAddresses = true;
    PlacementRequest vm = existing(nodes.getFirst(), new HeldDevice(GPU_TYPE, GPU, "0000:41:00"));

    assertEquals(
        new HeldDevice(GPU_TYPE, GPU, "0000:42:00"),
        NodeChoice.checkAdded(cluster(), nodes.getFirst().id(), vm, gpu()));

    PlacementRequest elsewhere = existing(pve2);
    NoNodeFitsException refused =
        assertThrows(
            NoNodeFitsException.class,
            () -> NodeChoice.checkAdded(cluster(), pve2.id(), elsewhere, gpu()));
    String text = refused.refusal().textForTenant();
    assertTrue(text.contains("no free device of the type \"gpu\""), text);
    assertTrue(text.contains("Ask an administrator to move the VM"), text);
    assertFalse(text.contains("pve2"), text);
  }

  @Test
  void onlyRulesThatTheDeviceBreaksCount() {
    NodeState server = withGpus("pve1", "0000:41:00");
    nodes = List.of(server, pve2);
    // The VM breaks this one already, and a device changes nothing about it.
    policies.add(policy(Effect.RUN_ON, Strength.REQUIRED, false, Set.of("linux"), pve2));
    PlacementRequest vm = existing(server);
    NodeChoice.checkAdded(cluster(), server.id(), vm, gpu());

    policies.add(
        new PolicyRule(
            UUID.randomUUID(),
            "no-gpus-here",
            HOST_GROUP,
            Set.of(server.id()),
            Effect.KEEP_OFF,
            Strength.REQUIRED,
            false,
            Set.of(),
            Set.of(),
            Set.of(),
            Set.of(GPU_TYPE)));
    NoNodeFitsException refused =
        assertThrows(
            NoNodeFitsException.class,
            () -> NodeChoice.checkAdded(cluster(), server.id(), vm, gpu()));
    assertEquals(
        List.of(Refusal.Rule.POLICY),
        refused.refusal().rules().stream().map(Refusal.Broken::rule).toList());
  }

  @Test
  void theFirstPciDeviceNeedsRealMemoryOnTheServer() {
    NodeState server =
        node(
            "pve1",
            true,
            6 * GIB,
            List.of("aes"),
            List.of(
                new NodeDevices(GPU, null, List.of("0000:41:00")), dongle("a", "1-1/0529:0001")));
    nodes = List.of(server);
    PlacementRequest vm = existing(server);
    holding(server);

    assertThrows(
        NoNodeFitsException.class, () -> NodeChoice.checkAdded(cluster(), server.id(), vm, gpu()));
    assertEquals("usb:a", NodeChoice.checkAdded(cluster(), server.id(), vm, dongles(1)).source());
  }

  @Test
  void otherVmsLeaveTheNodesWithFreeDevicesAlone() {
    NodeState gpuNode = withGpus("gpu1", "0000:41:00");
    nodes = List.of(gpuNode, pve2);
    put(pve2, 40 * GIB, 8);
    assertEquals("pve2", place(plain()));

    put(pve2, 24 * GIB, 8);
    assertEquals("gpu1", place(plain()), "until the others are full");
  }

  @Test
  void aVmWithADeviceNeedsRealMemory() {
    NodeState gpuNode = withGpus("gpu1", "0000:41:00");
    nodes = List.of(gpuNode, pve2);
    put(gpuNode, 62 * GIB, 1);

    Refusal refusal = refusalOf(gpus(1));
    assertEquals(
        "No server can run the VM \"web\": no server meets all of these: free devices of the type"
            + " \"gpu\", enough free memory.",
        refusal.textForTenant());
    assertEquals(
        List.of("not enough free memory"), refusal.details().get("gpu1"), refusal.toString());
  }

  // Policies

  @Test
  void aRequiredPolicyKeepsItsVmsOnTheHostGroup() {
    policies.add(policy(Effect.RUN_ON, Strength.REQUIRED, false, Set.of("windows"), pve3));
    PlacementRequest windows = vm(GIB, 1, "windows", null, null, 0);

    assertEquals("pve3", place(windows));
    assertEquals("pve1", place(plain()));
    nodes = List.of(pve1, pve2);
    Refusal refusal = refusalOf(windows);
    assertFalse(refusal.textForTenant().contains("windows-hosts"));
    assertTrue(refusal.textForAdministrator().contains("pve1 (policy windows-hosts)"));
  }

  @Test
  void anExclusivePolicyKeepsTheOthersAway() {
    policies.add(policy(Effect.RUN_ON, Strength.REQUIRED, true, Set.of("windows"), pve1));
    nodes = List.of(pve1);

    assertEquals("pve1", place(vm(GIB, 1, "windows", null, null, 0)));
    refusalOf(plain());
  }

  @Test
  void twoExclusivePoliciesShareAHostGroup() {
    policies.add(policy(Effect.RUN_ON, Strength.REQUIRED, true, Set.of("windows"), pve1));
    policies.add(policy(Effect.RUN_ON, Strength.REQUIRED, true, Set.of("linux"), pve1));
    nodes = List.of(pve1);

    assertEquals("pve1", place(vm(GIB, 1, "windows", null, null, 0)));
    assertEquals("pve1", place(plain()));
    refusalOf(vm(GIB, 1, "bsd", null, null, 0));
  }

  @Test
  void aPolicyCanKeepVmsOff() {
    policies.add(policy(Effect.KEEP_OFF, Strength.REQUIRED, false, Set.of("linux"), pve1, pve2));

    assertEquals("pve3", place(plain()));
    assertEquals("pve3", place(plain()));
    assertEquals("pve1", place(vm(GIB, 1, "windows", null, null, 0)));
  }

  @Test
  void aPreferredPolicyGivesWay() {
    policies.add(policy(Effect.RUN_ON, Strength.PREFERRED, false, Set.of("linux"), pve3));
    put(pve3, 60 * GIB, 8);

    assertEquals("pve3", place(plain()));
    nodes = List.of(pve1);
    assertEquals("pve1", place(plain()));
  }

  // Several VMs

  @Test
  void vmsOfABlueprintAreCheckedTogether() {
    GroupRule group = group(Kind.APART, Strength.REQUIRED);
    NodeChoice.check(cluster(), List.of(in(group), in(group), in(group)));

    assertThrows(
        NoNodeFitsException.class,
        () -> NodeChoice.check(cluster(), List.of(in(group), in(group), in(group), in(group))));
  }

  @Test
  void theVmWithTheFewestNodesIsCheckedFirst() {
    GroupRule group = group(Kind.APART, Strength.REQUIRED);
    NodeState roomy = node("a", true, 512 * GIB, List.of("aes", "avx2"), List.of());
    NodeState old = node("b", true, 64 * GIB, List.of("aes"), List.of());
    nodes = List.of(roomy, old);

    // The first one alone would take the only node that the second one can use.
    NodeChoice.check(
        cluster(), List.of(in(group), vm(GIB, 1, null, group, cpu(Set.of("avx2"), null), 0)));
  }
}
