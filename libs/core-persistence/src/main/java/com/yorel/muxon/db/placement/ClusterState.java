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
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Everything that the choice of a node depends on.
 *
 * @param policies those of the datacenter
 * @param offeredSources what the PCI device types of the datacenter stand for
 * @param recordsAddresses whether Muxon picks the very device, because the hypervisor does not
 * @param rules how much the servers may give out
 */
public record ClusterState(
    List<NodeState> nodes,
    List<PlacedVm> vms,
    List<PolicyRule> policies,
    Set<String> offeredSources,
    boolean recordsAddresses,
    CapacityRules rules) {

  public ClusterState(
      List<NodeState> nodes,
      List<PlacedVm> vms,
      List<PolicyRule> policies,
      Set<String> offeredSources,
      boolean recordsAddresses) {
    this(nodes, vms, policies, offeredSources, recordsAddresses, CapacityRules.NONE);
  }

  ClusterState without(UUID vmId) {
    return new ClusterState(
        nodes,
        vms.stream().filter(vm -> !vm.id().equals(vmId)).toList(),
        policies,
        offeredSources,
        recordsAddresses,
        rules);
  }

  /** The same after one more VM got its node. */
  public ClusterState with(PlacedVm vm) {
    List<PlacedVm> more = new ArrayList<>(vms);
    more.add(vm);
    return new ClusterState(nodes, more, policies, offeredSources, recordsAddresses, rules);
  }
}
