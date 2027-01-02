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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Finds VMs that are on a node where the rules do not want them. */
public final class Compliance {

  public enum RuleKind {
    GROUP,
    POLICY,
    CPU_TYPE
  }

  /**
   * A VM on a node.
   *
   * @param stopped whether it can move without anybody noticing
   * @param movesWhileRunning whether it may move while it runs
   * @param moving whether it has a move that runs or waits
   */
  public record Resident(
      PlacementRequest request,
      UUID nodeId,
      boolean stopped,
      boolean movesWhileRunning,
      boolean moving) {}

  /**
   * A rule that a VM breaks.
   *
   * @param ruleId for a CPU type the ID of the VM, which has only one
   * @param required false when the rule only holds when possible
   * @param homeId where the other VMs of a group are that keeps its VMs together, otherwise null
   */
  public record Break(
      RuleKind kind,
      UUID ruleId,
      String name,
      boolean required,
      GroupRule.Kind groupRule,
      UUID homeId) {}

  private final Map<UUID, NodeState> nodes;
  private final List<Resident> residents;
  private final List<PolicyRule> policies;
  private final Map<UUID, List<Break>> found = new HashMap<>();

  private Compliance(List<NodeState> nodes, List<Resident> residents, List<PolicyRule> policies) {
    this.nodes = nodes.stream().collect(Collectors.toMap(NodeState::id, node -> node));
    this.residents = residents;
    this.policies = policies;
  }

  /**
   * @return what each VM breaks; VMs that comply are not in it. Of a broken group, it has the VMs
   *     that should move so that the group is right again
   */
  public static Map<UUID, List<Break>> check(
      List<NodeState> nodes, List<Resident> residents, List<PolicyRule> policies) {
    Compliance check = new Compliance(nodes, residents, policies);
    residents.forEach(check::checkPolicies);
    residents.forEach(check::checkCpuType);
    residents.stream()
        .filter(vm -> vm.request().group() != null)
        .collect(Collectors.groupingBy(vm -> vm.request().group().id()))
        .values()
        .forEach(check::checkGroup);
    return check.found;
  }

  private void add(Resident vm, Break broken) {
    found.computeIfAbsent(vm.request().vmId(), id -> new ArrayList<>()).add(broken);
  }

  private void checkPolicies(Resident vm) {
    for (PolicyRule policy : policies) {
      if (policy.isBrokenBy(vm.request().traits(), vm.nodeId(), policies)) {
        boolean required = policy.isViolatedBy(vm.request().traits(), vm.nodeId(), policies);
        add(vm, new Break(RuleKind.POLICY, policy.id(), policy.name(), required, null, null));
      }
    }
  }

  private void checkCpuType(Resident vm) {
    CpuNeed type = vm.request().cpuType();
    NodeState node = nodes.get(vm.nodeId());
    // The CPU of a node that was never read is not wrong.
    if (type != null
        && node != null
        && node.cpuFlags() != null
        && !type.fits(node.cpuVendor(), node.cpuFlags())) {
      add(vm, new Break(RuleKind.CPU_TYPE, vm.request().vmId(), type.name(), true, null, null));
    }
  }

  private void checkGroup(List<Resident> members) {
    Map<UUID, List<Resident>> byNode =
        members.stream().collect(Collectors.groupingBy(Resident::nodeId));
    if (members.getFirst().request().group().kind() == GroupRule.Kind.APART) {
      for (List<Resident> together : byNode.values()) {
        together.stream()
            .sorted(easiestToMove())
            .limit(together.size() - 1L)
            .toList()
            .forEach(vm -> addGroup(vm, null));
      }
      return;
    }
    if (byNode.size() > 1) {
      UUID home = homeOf(byNode);
      members.stream().filter(vm -> !vm.nodeId().equals(home)).forEach(vm -> addGroup(vm, home));
    }
  }

  private void addGroup(Resident vm, UUID home) {
    GroupRule group = vm.request().group();
    add(
        vm,
        new Break(
            RuleKind.GROUP,
            group.id(),
            group.name(),
            group.strength() == Strength.REQUIRED,
            group.kind(),
            home));
  }

  /** One that has to go anyway comes first, then one that nobody would notice. */
  private Comparator<Resident> easiestToMove() {
    return Comparator.comparing((Resident vm) -> !vm.moving())
        .thenComparing(vm -> !found.containsKey(vm.request().vmId()))
        .thenComparing(vm -> !vm.stopped())
        .thenComparing(vm -> !vm.movesWhileRunning())
        .thenComparing(vm -> vm.request().memoryMb())
        .thenComparing(vm -> vm.request().name())
        .thenComparing(vm -> vm.request().vmId());
  }

  /** The node where the fewest VMs have to move to. */
  private UUID homeOf(Map<UUID, List<Resident>> byNode) {
    return byNode.entrySet().stream()
        .min(
            Comparator.comparing(
                    (Map.Entry<UUID, List<Resident>> entry) -> !isReady(entry.getKey()))
                .thenComparing(
                    entry ->
                        -entry.getValue().stream()
                            .filter(vm -> !found.containsKey(vm.request().vmId()))
                            .count())
                .thenComparing(
                    entry ->
                        -entry.getValue().stream().mapToLong(vm -> vm.request().memoryMb()).sum())
                .thenComparing(Map.Entry::getKey))
        .orElseThrow()
        .getKey();
  }

  private boolean isReady(UUID nodeId) {
    NodeState node = nodes.get(nodeId);
    return node != null && node.ready();
  }
}
