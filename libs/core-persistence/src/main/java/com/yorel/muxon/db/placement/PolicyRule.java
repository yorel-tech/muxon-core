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

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * A placement policy of the platform. Every condition that is not empty must hold for a VM.
 *
 * @param nodes the nodes of its host group
 * @param exclusive whether only VMs with an exclusive policy of the host group may use its nodes
 */
public record PolicyRule(
    UUID id,
    String name,
    UUID hostGroupId,
    Set<UUID> nodes,
    Effect effect,
    Strength strength,
    boolean exclusive,
    Set<String> osTypes,
    Set<UUID> tenantIds,
    Set<UUID> templateIds,
    Set<UUID> deviceTypeIds) {

  public enum Effect {
    RUN_ON,
    KEEP_OFF
  }

  public boolean appliesTo(VmTraits vm) {
    return (osTypes.isEmpty() || (vm.os() != null && osTypes.contains(vm.os())))
        && (tenantIds.isEmpty() || tenantIds.contains(vm.tenantId()))
        && (templateIds.isEmpty()
            || (vm.templateId() != null && templateIds.contains(vm.templateId())))
        && (deviceTypeIds.isEmpty()
            || vm.deviceTypeIds().stream().anyMatch(deviceTypeIds::contains));
  }

  /** Whether a VM on this node breaks the policy. */
  public boolean isBrokenBy(VmTraits vm, UUID nodeId, Collection<PolicyRule> all) {
    boolean inside = nodes.contains(nodeId);
    if (appliesTo(vm) && inside == (effect == Effect.KEEP_OFF)) {
      return true;
    }
    return exclusive
        && inside
        && all.stream()
            .noneMatch(
                other ->
                    other.exclusive
                        && other.hostGroupId.equals(hostGroupId)
                        && other.appliesTo(vm));
  }

  /** Whether a VM on this node does something that must not be. */
  public boolean isViolatedBy(VmTraits vm, UUID nodeId, Collection<PolicyRule> all) {
    // An exclusive policy keeps other VMs away, whatever its strength.
    boolean mustHold = strength == Strength.REQUIRED || (exclusive && !appliesTo(vm));
    return mustHold && isBrokenBy(vm, nodeId, all);
  }
}
