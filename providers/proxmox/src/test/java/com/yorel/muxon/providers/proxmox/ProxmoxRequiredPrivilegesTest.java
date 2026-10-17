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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxRequiredPrivileges.CapabilityProbe;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Validates the example token role against the readiness probes: every probed privilege MUST be
 * covered by the documented role, and the role MUST NOT contain wildcards or full-admin rights.
 */
class ProxmoxRequiredPrivilegesTest {

  @Test
  void exampleRoleCoversEveryProbedPrivilege() {
    Set<String> probed =
        ProxmoxRequiredPrivileges.PROBES.stream()
            .map(CapabilityProbe::privilege)
            .collect(Collectors.toSet());
    Set<String> rolePrivs = new HashSet<>(ProxmoxRequiredPrivileges.exampleRole().privileges());

    assertTrue(
        rolePrivs.containsAll(probed),
        "example role is missing probed privileges: "
            + probed.stream().filter(p -> !rolePrivs.contains(p)).toList());
  }

  @Test
  void exampleRoleHasNoAdminOrWildcardPrivileges() {
    for (String privilege : ProxmoxRequiredPrivileges.exampleRole().privileges()) {
      assertFalse(privilege.contains("*"), "wildcard privilege: " + privilege);
    }
    assertFalse(
        ProxmoxRequiredPrivileges.exampleRole().privileges().contains("Administrator"));
    assertFalse(
        ProxmoxRequiredPrivileges.exampleRole().privileges().contains("Permissions.Modify"));
    assertFalse(ProxmoxRequiredPrivileges.exampleRole().privileges().contains("User.Modify"));
  }

  @Test
  void probesDistinguishAuditFromMutation() {
    long mutations =
        ProxmoxRequiredPrivileges.PROBES.stream()
            .filter(p -> p.id().startsWith("mutate-"))
            .count();
    long audits =
        ProxmoxRequiredPrivileges.PROBES.stream().filter(p -> p.id().startsWith("audit-")).count();
    assertTrue(mutations >= 3, "expected SDN, VM, and firewall mutation probes");
    assertTrue(audits >= 2, "expected node/SDN audit probes");
    // Sys.Modify (firewall writes) is never required for reads.
    assertTrue(
        ProxmoxRequiredPrivileges.PROBES.stream()
            .filter(p -> p.id().startsWith("audit-"))
            .noneMatch(p -> p.privilege().equals("Sys.Modify")));
  }
}
