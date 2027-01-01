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

import com.yorel.muxon.db.placement.Refusal.Broken;
import com.yorel.muxon.db.placement.Refusal.Rule;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.ToDoubleFunction;

/** What the servers of a datacenter have, what they have given out, and what still fits. */
public final class Capacity {

  /** For sums of fractions of a CPU. */
  private static final double TOLERANCE = 1e-6;

  /**
   * An amount of memory and CPU.
   *
   * @param memoryMb a whole number, except after a ratio
   */
  public record Amount(double memoryMb, double cpus) {
    static final Amount NONE = new Amount(0, 0);

    Amount plus(double memory, double cpu) {
      return new Amount(memoryMb + memory, cpus + cpu);
    }
  }

  /** What a VM counts as. */
  private record Size(
      UUID grantId, long memoryMb, int cpus, Guarantee guarantee, long fixedMemoryMb) {
    static final Size NONE = new Size(null, 0, 0, Guarantee.NONE, 0);
  }

  /** What the VMs on a node count as together. */
  private static final class Load {
    private Amount given = Amount.NONE;
    private Guarantee guaranteed = Guarantee.NONE;
    private long fixedMemoryMb;

    private void add(Size vm) {
      given = given.plus(vm.memoryMb(), vm.cpus());
      guaranteed = guaranteed.plus(vm.guarantee());
      fixedMemoryMb += vm.fixedMemoryMb();
    }
  }

  private final List<NodeState> nodes;
  private final CapacityRules rules;
  private final Map<UUID, Load> byNode = new HashMap<>();
  private final Map<UUID, Guarantee> byGrant = new HashMap<>();
  private Amount given = Amount.NONE;

  public Capacity(ClusterState cluster) {
    nodes = cluster.nodes();
    rules = cluster.rules();
    for (NodeState node : nodes) {
      Load load = new Load();
      // Muxon cannot take anything back from VMs that it does not manage.
      load.given = new Amount(node.otherMemoryMb(), node.otherVcpus());
      load.fixedMemoryMb = node.otherMemoryMb();
      byNode.put(node.id(), load);
      given = given.plus(node.otherMemoryMb(), node.otherVcpus());
    }
    Set<UUID> counted = new HashSet<>();
    for (PlacedVm vm : cluster.vms()) {
      Load load = byNode.get(vm.nodeId());
      if (load != null) {
        load.add(
            size(vm.grantId(), vm.memoryMb(), vm.cpus(), vm.guarantee(), !vm.devices().isEmpty()));
        // A VM on its way needs room on both servers, but the datacenter gives it out once.
        if (vm.id() != null && !counted.add(vm.id())) {
          continue;
        }
        given = given.plus(vm.memoryMb(), vm.cpus());
        if (vm.grantId() != null) {
          byGrant.merge(vm.grantId(), vm.guarantee(), Guarantee::plus);
        }
      }
    }
  }

  private static Size size(
      UUID grantId, long memoryMb, int cpus, Guarantee guarantee, boolean hasDevices) {
    return new Size(
        grantId, memoryMb, cpus, guarantee, leastMemoryMb(memoryMb, guarantee, hasDevices));
  }

  /** The memory that a VM keeps when the hypervisor takes back what it can. */
  public static long leastMemoryMb(long memoryMb, Guarantee guarantee, boolean hasDevices) {
    // The memory of a VM with a device is taken as a whole when it starts.
    return hasDevices ? memoryMb : Math.max(guarantee.memoryMb(), (memoryMb + 1) / 2);
  }

  private static Size size(PlacementRequest vm) {
    return vm == null
        ? Size.NONE
        : size(vm.grantId(), vm.memoryMb(), vm.cpus(), vm.guarantee(), !vm.devices().isEmpty());
  }

  // Checks

  /**
   * What keeps a VM from having this size on a node. Only what grows is checked.
   *
   * @param before the size it has now, which is not part of the cluster; null for a new VM
   */
  List<Broken> broken(NodeState node, PlacementRequest before, PlacementRequest after) {
    List<Broken> broken = brokenOnNode(node, size(before), size(after));
    if (!fitsDatacenter(size(before), size(after))) {
      broken.add(new Broken(Rule.CAPACITY, null));
    }
    return broken;
  }

  /**
   * What keeps a VM from a node of the datacenter where it already is, so that the datacenter gives
   * out no more than before.
   */
  List<Broken> brokenOnNode(NodeState node, PlacementRequest vm) {
    return brokenOnNode(node, Size.NONE, size(vm));
  }

  private List<Broken> brokenOnNode(NodeState node, Size before, Size after) {
    List<Broken> broken = new ArrayList<>();
    Load load = byNode.get(node.id());
    long usable = rules.usableMemoryMb(node);
    boolean memoryGrows = after.memoryMb() > before.memoryMb();
    boolean cpusGrow = after.cpus() > before.cpus();
    if (rules.memoryRatio() != null
        && memoryGrows
        && exceeds(load.given.memoryMb() + after.memoryMb(), usable * rules.memoryRatio())) {
      broken.add(new Broken(Rule.MEMORY, null));
    }
    if (rules.cpuRatio() != null
        && cpusGrow
        && exceeds(load.given.cpus() + after.cpus(), node.cpus() * rules.cpuRatio())) {
      broken.add(new Broken(Rule.CPU, null));
    }
    boolean cpusTooMuch =
        rules.guaranteesCpus()
            && after.guarantee().cpus() > before.guarantee().cpus()
            && exceeds(load.guaranteed.cpus() + after.guarantee().cpus(), node.cpus());
    boolean memoryTooMuch =
        rules.reclaimsMemory()
            && after.fixedMemoryMb() > before.fixedMemoryMb()
            && exceeds(load.fixedMemoryMb + after.fixedMemoryMb(), usable);
    if (cpusTooMuch || memoryTooMuch) {
      broken.add(new Broken(Rule.GUARANTEE, null));
    }
    return broken;
  }

  private static boolean exceeds(double wanted, double available) {
    return wanted > available + TOLERANCE;
  }

  /** Whether the VMs still leave room for the guarantees that nobody uses yet. */
  private boolean fitsDatacenter(Size before, Size after) {
    Amount room = withoutSpare();
    if (rules.memoryRatio() != null && (rules.guaranteesMemory() || rules.spareNodes() > 0)) {
      double had = given.memoryMb() + before.memoryMb() + unused(before).memoryMb();
      double has = given.memoryMb() + after.memoryMb() + unused(after).memoryMb();
      if (exceeds(has, had) && exceeds(has, room.memoryMb() * rules.memoryRatio())) {
        return false;
      }
    }
    if (rules.cpuRatio() != null && (rules.guaranteesCpus() || rules.spareNodes() > 0)) {
      double had = given.cpus() + before.cpus() + unused(before).cpus();
      double has = given.cpus() + after.cpus() + unused(after).cpus();
      return !(exceeds(has, had) && exceeds(has, room.cpus() * rules.cpuRatio()));
    }
    return true;
  }

  /** What is guaranteed to tenants and not to one of their VMs, with this VM among them. */
  private Guarantee unused(Size vm) {
    Guarantee unused = Guarantee.NONE;
    for (GrantShare share : rules.shares()) {
      Guarantee used = usedBy(share.grantId());
      if (share.grantId().equals(vm.grantId())) {
        used = used.plus(vm.guarantee());
      }
      unused = unused.plus(share.amount().minus(used).or(Guarantee.NONE));
    }
    return unused;
  }

  // Sums

  /** What the VMs of a tenant have guaranteed. */
  public Guarantee usedBy(UUID grantId) {
    return byGrant.getOrDefault(grantId, Guarantee.NONE);
  }

  /** What the servers have. */
  public Amount installed() {
    return sum(0, NodeState::memoryMb);
  }

  /** What VMs can have, without a ratio. */
  public Amount usable() {
    return sum(0, rules::usableMemoryMb);
  }

  private Amount withoutSpare() {
    return sum(rules.spareNodes(), rules::usableMemoryMb);
  }

  /** The sum over all servers but the largest ones, which are others for memory than for CPU. */
  private Amount sum(int leftOut, ToDoubleFunction<NodeState> memoryMb) {
    return new Amount(largestLeftOut(leftOut, memoryMb), largestLeftOut(leftOut, NodeState::cpus));
  }

  private double largestLeftOut(int leftOut, ToDoubleFunction<NodeState> value) {
    return nodes.stream()
        .map(value::applyAsDouble)
        .sorted(Comparator.reverseOrder())
        .skip(leftOut)
        .mapToDouble(Double::doubleValue)
        .sum();
  }

  /** What all VMs on the servers were given, also those that Muxon does not manage. */
  public Amount given() {
    return given;
  }

  /** What can be guaranteed to all tenants together. */
  public Guarantee guaranteeable() {
    Amount room = withoutSpare();
    long others = nodes.stream().mapToLong(NodeState::otherMemoryMb).sum();
    return new Guarantee(room.cpus(), Math.max(0, (long) room.memoryMb() - others));
  }

  /** What is guaranteed to all tenants together. */
  public Guarantee guaranteed() {
    return rules.shares().stream()
        .map(share -> share.amount().or(usedBy(share.grantId())))
        .reduce(Guarantee.NONE, Guarantee::plus);
  }

  /** What is guaranteed beyond the hardware, zero when all is covered. */
  public Guarantee missing() {
    Guarantee missing = guaranteed().minus(guaranteeable());
    return new Guarantee(
        missing.cpus() > TOLERANCE ? missing.cpus() : 0, Math.max(0, missing.memoryMb()));
  }
}
