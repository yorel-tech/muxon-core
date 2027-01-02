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

import com.yorel.muxon.db.placement.GroupRule.Kind;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PolicyRule.Effect;
import com.yorel.muxon.db.placement.Refusal.Broken;
import com.yorel.muxon.db.placement.Refusal.Rule;
import com.yorel.muxon.providers.UsbSource;
import com.yorel.muxon.providers.usage.NodeDevices;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Chooses the node of a new VM, for every hypervisor alike. Nodes that break a rule are left out.
 * Among the others, the VMs are spread by the memory and CPUs that they were given, not by what
 * they use right now, because a new VM uses nothing yet.
 */
public final class NodeChoice {

  /** Nodes whose free memory differs by less than this share of the largest node are equal. */
  private static final double SAME_MEMORY = 0.05;

  private static final class Load {
    private long memoryMb;
    private long vcpus;
    private int vms;
  }

  private final ClusterState cluster;
  private final Map<UUID, Load> loads = new HashMap<>();
  private final Capacity capacity;

  private NodeChoice(ClusterState cluster) {
    this.cluster = cluster;
    this.capacity = new Capacity(cluster);
    for (NodeState node : cluster.nodes()) {
      Load load = new Load();
      load.memoryMb = node.otherMemoryMb();
      load.vcpus = node.otherVcpus();
      load.vms = node.otherGuests();
      loads.put(node.id(), load);
    }
    for (PlacedVm vm : cluster.vms()) {
      Load load = loads.get(vm.nodeId());
      if (load != null) {
        load.memoryMb += vm.memoryMb();
        load.vcpus += vm.cpus();
        load.vms++;
      }
    }
  }

  /**
   * @return the VM on its node
   * @throws NoNodeFitsException if every node breaks a rule
   */
  public static PlacedVm choose(ClusterState cluster, PlacementRequest vm) {
    return new NodeChoice(cluster).choose(vm);
  }

  /**
   * Checks that VMs can be created together.
   *
   * @throws NoNodeFitsException if one of them would not get a node
   */
  public static void check(ClusterState cluster, List<PlacementRequest> vms) {
    NodeChoice first = new NodeChoice(cluster);
    // The one with the fewest nodes to go on first, or the others could take them all.
    List<PlacementRequest> order =
        vms.stream()
            .sorted(Comparator.comparingLong((PlacementRequest vm) -> first.fitting(vm).size()))
            .toList();
    ClusterState state = cluster;
    for (PlacementRequest vm : order) {
      state = state.with(choose(state, vm));
    }
  }

  /**
   * What a node means for a VM that is to move.
   *
   * @param against the rules that keep it from there, none if it can go
   * @param preferences those that it would break there
   */
  public record MoveTarget(NodeState node, List<Broken> against, List<Broken> preferences) {}

  /**
   * Every other node than the one that the VM is on.
   *
   * @param cluster without the VM itself
   */
  public static List<MoveTarget> targets(ClusterState cluster, MoveRequest move) {
    NodeChoice choice = new NodeChoice(cluster);
    return cluster.nodes().stream()
        .filter(node -> !node.id().equals(move.from()))
        .map(
            node ->
                new MoveTarget(
                    node, choice.against(node, move), choice.brokenPreferences(node, move.vm())))
        .toList();
  }

  /**
   * The best node for a VM that is to move.
   *
   * @param cluster without the VM itself
   * @param wanted the node that somebody asked for, or null
   * @param orAnother whether another one may be taken when the VM cannot go on the wanted one
   * @throws NoNodeFitsException if it cannot go anywhere, or not on the wanted node
   */
  public static PlacedVm chooseForMove(
      ClusterState cluster, MoveRequest move, UUID wanted, boolean orAnother) {
    List<MoveTarget> targets = targets(cluster, move);
    List<NodeState> fitting =
        targets.stream()
            .filter(target -> target.against().isEmpty())
            .map(MoveTarget::node)
            .toList();
    List<NodeState> wished = fitting.stream().filter(node -> node.id().equals(wanted)).toList();
    boolean onlyWished = wanted != null && !orAnother;
    List<NodeState> nodes = !wished.isEmpty() || onlyWished ? wished : fitting;
    if (nodes.isEmpty()) {
      Map<String, List<Broken>> byNode = new LinkedHashMap<>();
      targets.stream()
          .filter(target -> !onlyWished || target.node().id().equals(wanted))
          .forEach(target -> byNode.put(target.node().name(), target.against()));
      throw new NoNodeFitsException(new Refusal(move.vm().name(), byNode));
    }
    NodeChoice choice = new NodeChoice(cluster);
    return choice.place(choice.best(nodes, move.vm()), move.vm());
  }

  private List<Broken> against(NodeState node, MoveRequest move) {
    List<Broken> against = new ArrayList<>();
    if (!node.ready()) {
      against.add(new Broken(Rule.NOT_READY, null));
    }
    against.addAll(brokenRules(node, move.vm()));
    addNew(against, capacity.brokenOnNode(node, move.vm()));
    // For a new VM too little memory can be only a drawback. Nobody should move a VM into it.
    if (!hasRoom(node, move.vm())) {
      addNew(against, List.of(new Broken(Rule.MEMORY, null)));
    }
    if (move.hostCpu() != null && !move.hostCpu().isSameAs(node.cpuVendor(), node.cpuFlags())) {
      against.add(new Broken(Rule.SAME_CPU, null));
    }
    move.objections()
        .getOrDefault(node.id(), List.of())
        .forEach(text -> against.add(new Broken(Rule.HYPERVISOR, text)));
    return against;
  }

  /**
   * Checks that a VM can have another size on the node where it is.
   *
   * @param cluster without the VM
   * @throws NoNodeFitsException if the datacenter may not give it that much
   */
  public static void checkGrowth(
      ClusterState cluster, UUID nodeId, PlacementRequest before, PlacementRequest after) {
    cluster.nodes().stream()
        .filter(node -> node.id().equals(nodeId))
        .findFirst()
        .ifPresent(
            node -> {
              List<Broken> broken = new Capacity(cluster).broken(node, before, after);
              if (!broken.isEmpty()) {
                throw new NoNodeFitsException(
                    new Refusal(after.name(), Map.of(node.name(), broken)));
              }
            });
  }

  /**
   * Checks that a VM can have one more device on the node where it is, and picks it.
   *
   * @param cluster with the VM and the devices that it has
   * @throws NoNodeFitsException if the node has none free, or the device would break a rule that
   *     the VM does not break already
   */
  public static HeldDevice checkAdded(
      ClusterState cluster, UUID nodeId, PlacementRequest before, DeviceNeed added) {
    NodeState node =
        cluster.nodes().stream()
            .filter(found -> found.id().equals(nodeId))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("The VM is not on one of the nodes"));
    NodeChoice all = new NodeChoice(cluster);
    NodeChoice others = new NodeChoice(cluster.without(before.vmId()));
    PlacementRequest after = before.with(added);
    List<Broken> broken = new ArrayList<>();
    if (all.free(node, added) < added.count()) {
      broken.add(new Broken(Rule.DEVICE_TYPE, added.name()));
    }
    List<Broken> already = others.rulesBesidesDevices(node, before);
    others.rulesBesidesDevices(node, after).stream()
        .filter(found -> !already.contains(found))
        .forEach(broken::add);
    others.capacity.broken(node, before, after).stream()
        .filter(found -> !broken.contains(found))
        .forEach(broken::add);
    if (!broken.isEmpty()) {
      throw new NoNodeFitsException(new Refusal(before.name(), Map.of(node.name(), broken), true));
    }
    return all.pick(node, added).getFirst();
  }

  private List<NodeState> candidates() {
    List<NodeState> ready = cluster.nodes().stream().filter(NodeState::ready).toList();
    // With none ready, the hypervisor may still know better.
    return ready.isEmpty() ? cluster.nodes() : ready;
  }

  private List<NodeState> fitting(PlacementRequest vm) {
    return candidates().stream().filter(node -> broken(node, vm).isEmpty()).toList();
  }

  private PlacedVm choose(PlacementRequest vm) {
    List<NodeState> fitting = fitting(vm);
    if (fitting.isEmpty()) {
      throw new NoNodeFitsException(refusal(vm));
    }
    return place(best(fitting, vm), vm);
  }

  private PlacedVm place(NodeState node, PlacementRequest vm) {
    return new PlacedVm(
        vm.vmId(),
        node.id(),
        vm.memoryMb(),
        vm.cpus(),
        vm.group() == null ? null : vm.group().id(),
        pickDevices(node, vm),
        vm.grantId(),
        vm.guarantee());
  }

  private Refusal refusal(PlacementRequest vm) {
    List<NodeState> candidates = candidates();
    Map<String, List<Broken>> byNode = new LinkedHashMap<>();
    for (NodeState node : cluster.nodes()) {
      byNode.put(
          node.name(),
          candidates.contains(node) ? broken(node, vm) : List.of(new Broken(Rule.NOT_READY, null)));
    }
    return new Refusal(vm.name(), byNode);
  }

  // Filter

  private List<Broken> broken(NodeState node, PlacementRequest vm) {
    List<Broken> broken = brokenRules(node, vm);
    addNew(broken, capacity.broken(node, null, vm));
    return broken;
  }

  private static void addNew(List<Broken> broken, List<Broken> more) {
    more.stream().filter(found -> !broken.contains(found)).forEach(broken::add);
  }

  private List<Broken> brokenRules(NodeState node, PlacementRequest vm) {
    List<Broken> broken = new ArrayList<>();
    for (DeviceNeed need : vm.devices()) {
      if (free(node, need) < need.count()) {
        addNew(broken, List.of(new Broken(Rule.DEVICE_TYPE, need.name())));
      }
    }
    broken.addAll(rulesBesidesDevices(node, vm));
    return broken;
  }

  /** All but free devices and what the datacenter may give out. */
  private List<Broken> rulesBesidesDevices(NodeState node, PlacementRequest vm) {
    List<Broken> broken = new ArrayList<>();
    if (vm.cpuType() != null && !vm.cpuType().fits(node.cpuVendor(), node.cpuFlags())) {
      broken.add(new Broken(Rule.CPU_TYPE, vm.cpuType().name()));
    }
    if (vm.group() != null
        && vm.group().strength() == Strength.REQUIRED
        && breaksGroup(node, vm.group())) {
      broken.add(
          new Broken(Rule.PLACEMENT_GROUP, vm.group().name(), vm.group().kind() == Kind.TOGETHER));
    }
    for (PolicyRule policy : cluster.policies()) {
      if (policy.isViolatedBy(vm.traits(), node.id(), cluster.policies())) {
        broken.add(new Broken(Rule.POLICY, policy.name()));
      }
    }
    if (node.storages() != null) {
      vm.storages().stream()
          .filter(storage -> !node.storages().contains(storage))
          .sorted()
          .forEach(storage -> broken.add(new Broken(Rule.STORAGE, storage)));
    }
    // The memory of a VM with a PCI device is taken as a whole when it starts.
    if (vm.locksMemory() && !hasRoom(node, vm)) {
      broken.add(new Broken(Rule.MEMORY, null));
    }
    return broken;
  }

  private boolean breaksGroup(NodeState node, GroupRule group) {
    List<UUID> nodes =
        cluster.vms().stream()
            .filter(vm -> group.id().equals(vm.groupId()))
            .map(PlacedVm::nodeId)
            .toList();
    return group.kind() == Kind.APART
        ? nodes.contains(node.id())
        : !nodes.isEmpty() && !nodes.contains(node.id());
  }

  private long freeMemory(NodeState node) {
    return node.memoryMb() - loads.get(node.id()).memoryMb;
  }

  private boolean hasRoom(NodeState node, PlacementRequest vm) {
    return node.memoryMb() == 0 || freeMemory(node) >= vm.memoryMb();
  }

  // Devices

  private List<HeldDevice> held(NodeState node, String source) {
    return cluster.vms().stream()
        .filter(vm -> node.id().equals(vm.nodeId()))
        .flatMap(vm -> vm.devices().stream())
        .filter(device -> device.source().equals(source))
        .toList();
  }

  private int free(NodeState node, DeviceNeed need) {
    return need.sources().stream().mapToInt(source -> free(node, source)).sum();
  }

  private int free(NodeState node, String source) {
    return free(node, source, held(node, source));
  }

  /**
   * @param held what VMs of Muxon have
   */
  public static int free(NodeState node, String source, Collection<HeldDevice> held) {
    return devices(node, source)
        .map(
            found -> {
              long present = held.stream().filter(device -> !isMissing(found, device)).count();
              return (int) Math.max(0, found.addresses().size() - found.taken() - present);
            })
        .orElse(0);
  }

  /** Whether the server no longer has the device of a VM. Only USB devices are unplugged. */
  public static boolean isMissing(NodeState node, HeldDevice device) {
    return node.devices() != null
        && UsbSource.isUsb(device.source())
        && devices(node, device.source()).map(found -> isMissing(found, device)).orElse(true);
  }

  private static boolean isMissing(NodeDevices found, HeldDevice device) {
    return UsbSource.isUsb(device.source())
        && (device.address() == null
            ? found.addresses().isEmpty()
            : !found.addresses().contains(device.address()));
  }

  private static Optional<NodeDevices> devices(NodeState node, String source) {
    return node.devices() == null
        ? Optional.empty()
        : node.devices().stream().filter(found -> found.source().equals(source)).findFirst();
  }

  private List<HeldDevice> pickDevices(NodeState node, PlacementRequest vm) {
    List<HeldDevice> picked = new ArrayList<>();
    for (DeviceNeed need : vm.devices()) {
      picked.addAll(pick(node, need));
    }
    return picked;
  }

  private List<HeldDevice> pick(NodeState node, DeviceNeed need) {
    List<HeldDevice> picked = new ArrayList<>();
    for (String source : need.sources()) {
      int free = Math.min(free(node, source), need.count() - picked.size());
      if (free <= 0) {
        continue;
      }
      NodeDevices found = devices(node, source).orElseThrow();
      Set<String> busy = new HashSet<>(found.takenAddresses());
      held(node, source).forEach(device -> busy.add(device.address()));
      List<String> addresses =
          found.addresses().stream().filter(address -> !busy.contains(address)).toList();
      for (int i = 0; i < free; i++) {
        picked.add(
            new HeldDevice(
                need.typeId(), source, cluster.recordsAddresses() ? addresses.get(i) : null));
      }
    }
    return picked;
  }

  // Rank

  private NodeState best(List<NodeState> fitting, PlacementRequest vm) {
    List<NodeState> nodes = fitting;
    int fewest =
        nodes.stream().mapToInt(node -> brokenPreferences(node, vm).size()).min().orElse(0);
    nodes = nodes.stream().filter(node -> brokenPreferences(node, vm).size() == fewest).toList();
    if (!vm.locksMemory()) {
      nodes = preferring(nodes, node -> !hasFreeDevices(node) && hasRoom(node, vm));
    }
    long mostFree = nodes.stream().mapToLong(this::freeMemory).max().orElse(0);
    double tolerance =
        SAME_MEMORY * cluster.nodes().stream().mapToLong(NodeState::memoryMb).max().orElse(0);
    return nodes.stream()
        .filter(node -> mostFree - freeMemory(node) <= tolerance)
        .min(
            Comparator.comparingDouble(this::vcpusPerCpu)
                .thenComparingInt(node -> loads.get(node.id()).vms)
                .thenComparing(NodeState::name))
        .orElseThrow();
  }

  private static List<NodeState> preferring(List<NodeState> nodes, Predicate<NodeState> preferred) {
    List<NodeState> found = nodes.stream().filter(preferred).toList();
    return found.isEmpty() ? nodes : found;
  }

  private List<Broken> brokenPreferences(NodeState node, PlacementRequest vm) {
    List<Broken> broken = new ArrayList<>();
    if (vm.group() != null
        && vm.group().strength() == Strength.PREFERRED
        && breaksGroup(node, vm.group())) {
      broken.add(
          new Broken(Rule.PLACEMENT_GROUP, vm.group().name(), vm.group().kind() == Kind.TOGETHER));
    }
    for (PolicyRule policy : cluster.policies()) {
      if (policy.strength() == Strength.PREFERRED
          && policy.appliesTo(vm.traits())
          && policy.nodes().contains(node.id()) == (policy.effect() == Effect.KEEP_OFF)) {
        broken.add(new Broken(Rule.POLICY, policy.name()));
      }
    }
    return broken;
  }

  private boolean hasFreeDevices(NodeState node) {
    return cluster.offeredSources().stream().anyMatch(source -> free(node, source) > 0);
  }

  private double vcpusPerCpu(NodeState node) {
    return (double) loads.get(node.id()).vcpus / Math.max(1, node.cpus());
  }
}
