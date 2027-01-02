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

import com.yorel.muxon.db.placement.Compliance.Break;
import com.yorel.muxon.db.placement.Compliance.Resident;
import com.yorel.muxon.db.placement.Compliance.RuleKind;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ComplianceTest {

  private final NodeState a = node("pve1", true, List.of("avx2"));
  private final NodeState b = node("pve2", true, List.of("sse4_2"));
  private final NodeState c = node("pve3", false, null);

  private static NodeState node(String name, boolean ready, List<String> flags) {
    return new NodeState(
        UUID.randomUUID(), name, ready, 65536, 8, "AMD", flags, null, null, 0, 0, 0);
  }

  private static Resident vm(NodeState on, GroupRule group, long memory) {
    return vm(on, group, memory, null, null);
  }

  private static Resident vm(NodeState on, GroupRule group, long memory, String os, CpuNeed cpu) {
    return new Resident(
        new PlacementRequest(
            UUID.randomUUID(),
            "vm-" + memory,
            memory,
            1,
            new VmTraits(os, UUID.randomUUID(), null, Set.of()),
            group,
            cpu,
            List.of(),
            Set.of()),
        on.id(),
        false,
        true,
        false);
  }

  private static UUID id(Resident vm) {
    return vm.request().vmId();
  }

  private static GroupRule group(GroupRule.Kind kind, Strength strength) {
    return new GroupRule(UUID.randomUUID(), "db", kind, strength);
  }

  private Map<UUID, List<Break>> check(List<PolicyRule> policies, Resident... vms) {
    return Compliance.check(List.of(a, b, c), List.of(vms), policies);
  }

  private PolicyRule runWindowsOn(NodeState node, Strength strength) {
    return new PolicyRule(
        UUID.randomUUID(),
        "windows",
        UUID.randomUUID(),
        Set.of(node.id()),
        PolicyRule.Effect.RUN_ON,
        strength,
        false,
        Set.of("windows"),
        Set.of(),
        Set.of(),
        Set.of());
  }

  @Test
  void aVmOnAServerThatItsPolicyDoesNotAllow() {
    Resident wrong = vm(b, null, 1, "windows", null);
    Resident right = vm(a, null, 2, "windows", null);
    Resident linux = vm(b, null, 3, "linux", null);

    var found = check(List.of(runWindowsOn(a, Strength.REQUIRED)), wrong, right, linux);

    assertEquals(Set.of(id(wrong)), found.keySet());
    assertEquals(RuleKind.POLICY, found.get(id(wrong)).getFirst().kind());
    assertTrue(found.get(id(wrong)).getFirst().required());
    assertFalse(
        check(List.of(runWindowsOn(a, Strength.PREFERRED)), wrong)
            .get(id(wrong))
            .getFirst()
            .required());
  }

  @Test
  void aCpuThatLacksWhatTheVmNeeds() {
    CpuNeed avx = new CpuNeed("fast", "x86-64-v3", Set.of("avx2"), null);
    Resident wrong = vm(b, null, 1, null, avx);

    // Nothing is known about the third one.
    var found = check(List.of(), wrong, vm(a, null, 2, null, avx), vm(c, null, 3, null, avx));

    assertEquals(Set.of(id(wrong)), found.keySet());
    assertEquals(RuleKind.CPU_TYPE, found.get(id(wrong)).getFirst().kind());
  }

  @Test
  void ofVmsThatShouldBeApartTheEasiestOneMoves() {
    GroupRule apart = group(GroupRule.Kind.APART, Strength.REQUIRED);
    Resident big = vm(a, apart, 8192);
    Resident small = vm(a, apart, 1024);
    Resident elsewhere = vm(b, apart, 512);
    assertEquals(Set.of(id(small)), check(List.of(), big, small, elsewhere).keySet());

    Resident stopped = new Resident(vm(a, apart, 16384).request(), a.id(), true, true, false);
    assertEquals(Set.of(id(stopped)), check(List.of(), big, stopped).keySet());

    // That one is on its way already, so no other has to go.
    Resident moving = new Resident(vm(a, apart, 32768).request(), a.id(), false, true, true);
    assertEquals(Set.of(id(moving)), check(List.of(), small, moving).keySet());

    // That one has to go because of its policy.
    Resident windows = vm(a, apart, 65536, "windows", null);
    assertEquals(
        Set.of(id(windows)),
        check(List.of(runWindowsOn(b, Strength.REQUIRED)), small, windows).keySet());
  }

  @Test
  void vmsThatShouldBeTogetherGoToWhereMostAre() {
    GroupRule together = group(GroupRule.Kind.TOGETHER, Strength.PREFERRED);
    Resident one = vm(a, together, 1024);
    Resident two = vm(a, together, 1024);
    Resident alone = vm(b, together, 8192);

    var found = check(List.of(), one, two, alone);

    assertEquals(Set.of(id(alone)), found.keySet());
    assertEquals(a.id(), found.get(id(alone)).getFirst().homeId());
    assertFalse(found.get(id(alone)).getFirst().required());
    // Nobody is sent to a server that is not ready.
    assertEquals(
        a.id(),
        check(List.of(), one, vm(c, together, 8192))
            .values()
            .iterator()
            .next()
            .getFirst()
            .homeId());
    assertEquals(Map.of(), check(List.of(), one, two));
  }
}
