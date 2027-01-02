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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Why no node can take a VM.
 *
 * @param byNode the rules that each node breaks, by its name. A tenant must not see this.
 * @param addedDevice whether the VM is there already and asks for one more device of its node
 */
public record Refusal(String vmName, Map<String, List<Broken>> byNode, boolean addedDevice) {

  public Refusal(String vmName, Map<String, List<Broken>> byNode) {
    this(vmName, byNode, false);
  }

  /** Every text for tenants starts like this. */
  public static final String PREFIX = "No server can run the VM ";

  /** Separates the text for tenants from the part for system administrators. */
  public static final String DETAILS = " Servers: ";

  private static final Set<Rule> ONE_FOR_ALL = Set.of(Rule.POLICY, Rule.STORAGE, Rule.HYPERVISOR);

  public enum Rule {
    DEVICE_TYPE,
    CPU_TYPE,
    PLACEMENT_GROUP,
    POLICY,
    STORAGE,
    MEMORY,
    /** The VM sees the CPU of its server, and the other one is different. */
    SAME_CPU,
    /** The hypervisor has something against the server, which the name says. */
    HYPERVISOR,
    CPU,
    GUARANTEE,
    CAPACITY,
    NOT_READY
  }

  /**
   * @param name of the device type, CPU type, group, policy or storage; null for the others
   * @param together for a group, whether it keeps its VMs on one node
   */
  public record Broken(Rule rule, String name, boolean together) {

    public Broken(Rule rule, String name) {
      this(rule, name, false);
    }

    /** For tenants, so without the name of a policy or storage. */
    String sentence() {
      return switch (rule) {
        case DEVICE_TYPE -> "no server has enough free devices of the type \"" + name + "\"";
        case CPU_TYPE -> "no server fits the CPU type \"" + name + "\"";
        case PLACEMENT_GROUP ->
            together
                ? "the placement group \""
                    + name
                    + "\" keeps its VMs on one server, which cannot take this one"
                : "the placement group \""
                    + name
                    + "\" keeps its VMs on different servers, and no other server is left";
        case POLICY -> "a policy of the platform allows no server";
        case STORAGE -> "no server has the storage that its disks and image need";
        case SAME_CPU -> "no server has the same CPU, which it needs while it runs";
        case HYPERVISOR -> "the hypervisor allows no server";
        case MEMORY -> "the datacenter has no room for a VM with this much memory";
        case CPU -> "the datacenter has no room for a VM with this many CPUs";
        case GUARANTEE -> "the datacenter has no room to guarantee this much to a VM";
        case CAPACITY -> "the datacenter has no room for a VM of this size";
        case NOT_READY -> "no server is ready";
      };
    }

    private String ofItsServer() {
      return switch (rule) {
        case DEVICE_TYPE -> "it has no free device of the type \"" + name + "\"";
        case POLICY -> "a policy of the platform does not allow it there";
        case MEMORY, GUARANTEE, CAPACITY ->
            "it has no room for all the memory of the VM, which this device needs";
        default -> sentence();
      };
    }

    /** The kind of rule, as API clients see it. */
    public String key() {
      return switch (rule) {
        case DEVICE_TYPE -> "deviceType";
        case CPU_TYPE -> "cpuType";
        case PLACEMENT_GROUP -> "placementGroup";
        case POLICY -> "policy";
        case STORAGE -> "storage";
        case MEMORY -> "memory";
        case SAME_CPU -> "sameCpu";
        case HYPERVISOR -> "hypervisor";
        case CPU -> "cpu";
        case GUARANTEE -> "guarantee";
        case CAPACITY -> "capacity";
        case NOT_READY -> "server";
      };
    }

    /** The name for tenants, or a sentence when they must not see it or there is none. */
    public String shownName() {
      return switch (rule) {
        case DEVICE_TYPE, CPU_TYPE, PLACEMENT_GROUP -> name;
        default -> sentence();
      };
    }

    private String thing() {
      return switch (rule) {
        case DEVICE_TYPE -> "free devices of the type \"" + name + "\"";
        case CPU_TYPE -> "the CPU type \"" + name + "\"";
        case PLACEMENT_GROUP -> "the placement group \"" + name + "\"";
        case POLICY -> "the policies of the platform";
        case STORAGE -> "the storage of its disks and image";
        case MEMORY -> "enough free memory";
        case SAME_CPU -> "the same CPU";
        case HYPERVISOR -> "the consent of the hypervisor";
        case CPU -> "enough free CPUs";
        case GUARANTEE -> "room for its guarantee";
        case CAPACITY -> "room in the datacenter";
        case NOT_READY -> "being ready";
      };
    }

    /** For system administrators. */
    public String detail() {
      return switch (rule) {
        case DEVICE_TYPE -> "not enough free devices of type " + name;
        case CPU_TYPE -> "does not fit CPU type " + name;
        case PLACEMENT_GROUP -> "placement group " + name;
        case POLICY -> "policy " + name;
        case STORAGE -> "no storage " + name;
        case MEMORY -> "not enough free memory";
        case SAME_CPU -> "another CPU";
        case HYPERVISOR -> name;
        case CPU -> "not enough free CPUs";
        case GUARANTEE -> "cannot guarantee this much";
        case CAPACITY -> "the rest of the datacenter is kept for guarantees and spare servers";
        case NOT_READY -> "not ready";
      };
    }
  }

  /** The rules that keep the VM from being created. A tenant may see these. */
  public List<Broken> rules() {
    List<List<Broken>> nodes =
        byNode.values().stream()
            .filter(broken -> broken.stream().noneMatch(b -> b.rule() == Rule.NOT_READY))
            .toList();
    Set<Rule> kinds = new LinkedHashSet<>();
    for (Rule rule : Rule.values()) {
      if (nodes.stream().anyMatch(broken -> broken.stream().anyMatch(b -> b.rule() == rule))) {
        kinds.add(rule);
      }
    }
    for (Rule rule : kinds) {
      if (nodes.stream().allMatch(broken -> broken.stream().anyMatch(b -> b.rule() == rule))) {
        return named(nodes, Set.of(rule));
      }
    }
    return named(nodes, kinds);
  }

  private static List<Broken> named(List<List<Broken>> nodes, Set<Rule> kinds) {
    List<Broken> found = new ArrayList<>();
    for (Rule rule : kinds) {
      List<Broken> ofKind =
          nodes.stream().flatMap(List::stream).filter(b -> b.rule() == rule).distinct().toList();
      // One policy or storage stands for all, because their names are not shown.
      found.addAll(ONE_FOR_ALL.contains(rule) ? ofKind.subList(0, 1) : ofKind);
    }
    return found;
  }

  /** Names no node, policy or storage. */
  public String textForTenant() {
    List<Broken> rules = rules();
    if (addedDevice) {
      return "The server of the VM \""
          + vmName
          + "\" cannot give it this device: "
          + rules.stream().map(Broken::ofItsServer).collect(Collectors.joining(", and "))
          + ". Ask an administrator to move the VM to another server.";
    }
    String reason =
        rules.isEmpty()
            ? "no server is ready"
            : rules.size() == 1
                ? rules.getFirst().sentence()
                : "no server meets all of these: "
                    + rules.stream().map(Broken::thing).collect(Collectors.joining(", "));
    return PREFIX + "\"" + vmName + "\": " + reason + ".";
  }

  /** Why each node is out, by its name. */
  public Map<String, List<String>> details() {
    return byNode.entrySet().stream()
        .collect(
            Collectors.toMap(
                Map.Entry::getKey,
                entry -> entry.getValue().stream().map(Broken::detail).toList(),
                (a, b) -> a,
                java.util.TreeMap::new));
  }

  public String textForAdministrator() {
    return textForTenant()
        + DETAILS
        + details().entrySet().stream()
            .map(entry -> entry.getKey() + " (" + String.join(", ", entry.getValue()) + ")")
            .collect(Collectors.joining(", "))
        + ".";
  }
}
