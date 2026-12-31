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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.db.placement.PolicyRule.Effect;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PlacementRulesTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID TEMPLATE = UUID.randomUUID();
  private static final UUID DEVICE = UUID.randomUUID();
  private static final UUID NODE = UUID.randomUUID();

  private static PolicyRule policy(
      Set<String> os, Set<UUID> tenants, Set<UUID> templates, Set<UUID> devices) {
    return new PolicyRule(
        UUID.randomUUID(),
        "p",
        UUID.randomUUID(),
        Set.of(NODE),
        Effect.RUN_ON,
        Strength.PREFERRED,
        true,
        os,
        tenants,
        templates,
        devices);
  }

  @Test
  void everyConditionOfAPolicyMustHold() {
    PolicyRule policy = policy(Set.of("windows"), Set.of(TENANT), Set.of(TEMPLATE), Set.of(DEVICE));

    assertTrue(policy.appliesTo(new VmTraits("windows", TENANT, TEMPLATE, Set.of(DEVICE))));
    assertFalse(policy.appliesTo(new VmTraits("linux", TENANT, TEMPLATE, Set.of(DEVICE))));
    assertFalse(policy.appliesTo(new VmTraits(null, TENANT, TEMPLATE, Set.of(DEVICE))));
    assertFalse(
        policy.appliesTo(new VmTraits("windows", UUID.randomUUID(), TEMPLATE, Set.of(DEVICE))));
    assertFalse(policy.appliesTo(new VmTraits("windows", TENANT, null, Set.of(DEVICE))));
    assertFalse(policy.appliesTo(new VmTraits("windows", TENANT, TEMPLATE, Set.of())));
  }

  @Test
  void anExclusivePolicyIsRequiredForTheOthersOnly() {
    PolicyRule policy = policy(Set.of("windows"), Set.of(), Set.of(), Set.of());
    VmTraits windows = new VmTraits("windows", TENANT, null, Set.of());
    VmTraits linux = new VmTraits("linux", TENANT, null, Set.of());

    assertTrue(policy.isViolatedBy(linux, NODE, List.of(policy)));
    assertFalse(policy.isViolatedBy(linux, UUID.randomUUID(), List.of(policy)));
    assertFalse(policy.isViolatedBy(windows, UUID.randomUUID(), List.of(policy)));
    assertTrue(policy.isBrokenBy(windows, UUID.randomUUID(), List.of(policy)));
  }

  @Test
  void aGroupIsMetWhenItsVmsAreWhereTheRuleWantsThem() {
    UUID other = UUID.randomUUID();

    assertEquals(GroupState.MET, apart());
    assertEquals(GroupState.MET, apart(NODE, other));
    assertEquals(GroupState.NOT_MET, apart(NODE, NODE, null));
    assertEquals(GroupState.UNKNOWN, apart(NODE, other, null));
    assertEquals(GroupState.MET, together(NODE, NODE));
    assertEquals(GroupState.NOT_MET, together(NODE, other));
    assertEquals(GroupState.UNKNOWN, together(NODE, null));
  }

  private static GroupState apart(UUID... nodes) {
    return GroupState.of(GroupRule.Kind.APART, Arrays.asList(nodes));
  }

  private static GroupState together(UUID... nodes) {
    return GroupState.of(GroupRule.Kind.TOGETHER, Arrays.asList(nodes));
  }
}
