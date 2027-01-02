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
package com.yorel.muxon.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PermissionRegistryTest {

  @Test
  void coreActionsAreRegisteredWithTheirScope() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();

    assertEquals(Optional.of(Permission.Scope.TENANT), registry.scopeOf("vm:create"));
    assertEquals(Optional.of(Permission.Scope.SYSTEM), registry.scopeOf("datacenter:manage"));
    assertEquals(Permission.values().length, registry.all().size());
    assertTrue(registry.isAvailable("network:edit"));
    assertFalse(registry.isKnown("vm:teleport"));
  }

  @Test
  void sameActionWithSameScopeFromSecondSourceIsAccepted() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();

    registry.register(
        "enterprise",
        List.of(new PermissionDefinition("role:manage", "Manage roles", Permission.Scope.SYSTEM)));

    assertEquals(Optional.of(Permission.Scope.SYSTEM), registry.scopeOf("role:manage"));
  }

  @Test
  void conflictingScopeIsRejectedAndRegistryUnchanged() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                registry.register(
                    "plugin:k8s",
                    List.of(
                        new PermissionDefinition("pod:read", "Read pods", Permission.Scope.TENANT),
                        new PermissionDefinition(
                            "vm:create", "Create VM", Permission.Scope.SYSTEM))));

    assertTrue(e.getMessage().contains("vm:create"), e.getMessage());
    assertTrue(e.getMessage().contains("core"), e.getMessage());
    assertFalse(registry.isKnown("pod:read"), "a rejected contribution must not be partly applied");
  }

  @Test
  void conflictingScopeWithinOneContributionIsRejected() {
    PermissionRegistry registry = new PermissionRegistry();

    assertThrows(
        IllegalStateException.class,
        () ->
            registry.register(
                "plugin:x",
                List.of(
                    new PermissionDefinition("x:read", "", Permission.Scope.TENANT),
                    new PermissionDefinition("x:read", "", Permission.Scope.SYSTEM))));
  }

  @Test
  void unavailableSourceKeepsActionsKnownButNotAvailable() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.register(
        "plugin:k8s",
        List.of(new PermissionDefinition("pod:read", "Read pods", Permission.Scope.TENANT)));

    registry.markUnavailable("plugin:k8s");

    assertTrue(registry.isKnown("pod:read"));
    assertFalse(registry.isAvailable("pod:read"));
    assertFalse(registry.availableActions().contains("pod:read"));

    registry.markAvailable("plugin:k8s");
    assertTrue(registry.isAvailable("pod:read"));
  }

  @Test
  void actionSharedWithAnAvailableSourceStaysAvailable() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.register(
        "plugin:x",
        List.of(new PermissionDefinition("vm:read", "Read vm", Permission.Scope.TENANT)));

    registry.markUnavailable("plugin:x");

    assertTrue(registry.isAvailable("vm:read"));
  }

  private static PermissionDefinition tenant(String action) {
    return new PermissionDefinition(action, "", Permission.Scope.TENANT);
  }

  @Test
  void replacingASourceRemovesWhatItNoLongerHas() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.replace(
        "plugin:a", List.of(tenant("a:read"), tenant("a:write")), java.util.Map.of(), true);
    registry.replace("plugin:a", List.of(tenant("a:read")), java.util.Map.of(), true);

    assertTrue(registry.isAvailable("a:read"));
    assertFalse(registry.isKnown("a:write"));
    assertTrue(registry.isAvailable("vm:read"));
    assertEquals(java.util.Set.of("plugin:a"), registry.sourcesOf("a:read"));
  }

  @Test
  void aDisabledSourceIsKnownButGivesNothing() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    RoleRegistry roles = new RoleRegistry(registry);
    java.util.Map<String, java.util.Set<String>> given =
        java.util.Map.of("a:read", java.util.Set.of(RoleRegistry.WORKLOAD_USER));
    registry.replace("plugin:a", List.of(tenant("a:read")), given, true);
    assertTrue(roles.getActionsForRole(RoleRegistry.WORKLOAD_USER).contains("a:read"));
    assertFalse(roles.getActionsForRole(RoleRegistry.WORKLOAD_OPERATOR).contains("a:read"));
    assertTrue(roles.getActionsForRole(RoleRegistry.TENANT_ADMIN).contains("a:read"));

    registry.replace("plugin:a", List.of(tenant("a:read")), given, false);

    assertTrue(registry.isKnown("a:read"));
    for (RoleRegistry.Role role : roles.getRoles()) {
      assertFalse(roles.getActionsForRole(role.name()).contains("a:read"), role.name());
    }
  }

  @Test
  void aReplacedActionCanChangeItsScope() {
    PermissionRegistry registry = new PermissionRegistry();
    registry.replace("plugin:a", List.of(tenant("a:read")), java.util.Map.of(), true);
    registry.replace(
        "plugin:a",
        List.of(new PermissionDefinition("a:read", "", Permission.Scope.SYSTEM)),
        java.util.Map.of(),
        true);
    assertEquals(Permission.Scope.SYSTEM, registry.scopeOf("a:read").orElseThrow());
  }
}
