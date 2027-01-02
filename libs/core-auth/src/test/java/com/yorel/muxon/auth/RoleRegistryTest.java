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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class RoleRegistryTest {

  private static final Set<String> MUTATING_NETWORK_OR_STACK =
      Set.of("vpc:manage", "vpc:edit", "network:edit", "subnet_rbac:manage", "ipam:manage");

  private final RoleRegistry roles = new RoleRegistry();

  private static Set<String> coreActions(Permission.Scope... scopes) {
    Set<Permission.Scope> wanted = Set.of(scopes);
    return Arrays.stream(Permission.values())
        .filter(p -> wanted.contains(p.getScope()))
        .map(Permission::getAction)
        .collect(Collectors.toSet());
  }

  @Test
  void systemAdminHoldsEveryAvailableAction() {
    assertEquals(
        coreActions(
            Permission.Scope.SYSTEM, Permission.Scope.TENANT, Permission.Scope.TENANT_GLOBAL),
        roles.getActionsForRole(RoleRegistry.SYSTEM_ADMIN));
  }

  @Test
  void adminRolesIncludeActionsContributedLater() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.register(
        "enterprise",
        List.of(
            new PermissionDefinition("catalog:approve", "", Permission.Scope.SYSTEM),
            new PermissionDefinition("vpc_peering:manage", "", Permission.Scope.TENANT)));
    RoleRegistry withEnterprise = new RoleRegistry(registry);

    Set<String> systemAdmin = withEnterprise.getActionsForRole(RoleRegistry.SYSTEM_ADMIN);
    Set<String> tenantAdmin = withEnterprise.getActionsForRole(RoleRegistry.TENANT_ADMIN);

    assertTrue(systemAdmin.containsAll(Set.of("catalog:approve", "vpc_peering:manage")));
    assertTrue(tenantAdmin.contains("vpc_peering:manage"));
    assertFalse(tenantAdmin.contains("catalog:approve"));

    registry.markUnavailable("enterprise");
    assertFalse(
        withEnterprise.getActionsForRole(RoleRegistry.SYSTEM_ADMIN).contains("catalog:approve"));
  }

  @Test
  void workloadRolesHaveTheBackupActionsOnlyWhereTheyExist() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.register(
        "enterprise",
        List.of(
            new PermissionDefinition("backup:read", "", Permission.Scope.TENANT),
            new PermissionDefinition("backup:create", "", Permission.Scope.TENANT),
            new PermissionDefinition("backup:restore", "", Permission.Scope.TENANT)));
    RoleRegistry withEnterprise = new RoleRegistry(registry);

    assertEquals(
        Map.of(
            "managePolicies", false,
            "view", true,
            "create", true,
            "manage", false,
            "restore", false),
        withEnterprise
            .getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_OPERATOR))
            .get("backup"));
    assertFalse(
        withEnterprise.getActionsForRole(RoleRegistry.WORKLOAD_USER).contains("backup:create"));
    assertFalse(
        roles
            .getCapabilitiesForRoles(List.of(RoleRegistry.SYSTEM_ADMIN))
            .get("backup")
            .containsValue(true));
  }

  @Test
  void placementGroupsAndMovesAreInCoreAndTheOtherPlacementActionsAreNot() {
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.register(
        "enterprise",
        List.of(new PermissionDefinition("placement_policy:read", "", Permission.Scope.SYSTEM)));
    RoleRegistry withEnterprise = new RoleRegistry(registry);
    var operator =
        withEnterprise
            .getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_OPERATOR))
            .get("placement");
    var user =
        withEnterprise
            .getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_USER))
            .get("placement");

    assertEquals(true, operator.get("manageGroups"));
    assertEquals(false, operator.get("viewPolicies"));
    assertEquals(false, operator.get("moveVms"));
    assertEquals(true, user.get("viewGroups"));
    assertEquals(false, user.get("manageGroups"));
    assertEquals(
        Map.of(
            "viewGroups", true,
            "manageGroups", true,
            "viewPolicies", false,
            "managePolicies", false,
            "viewHardware", false,
            "manageHardware", false,
            "moveVms", true),
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.SYSTEM_ADMIN)).get("placement"));
  }

  @Test
  void tenantAdminHoldsExactlyTheTenantActions() {
    Set<String> actions = roles.getActionsForRole(RoleRegistry.TENANT_ADMIN);

    assertEquals(coreActions(Permission.Scope.TENANT, Permission.Scope.TENANT_GLOBAL), actions);
    assertTrue(
        actions.containsAll(
            Set.of(
                "vpc:read",
                "vpc:edit",
                "vpc:manage",
                "network:edit",
                "subnet_rbac:manage",
                "ipam:manage",
                "stack:read",
                "stack:edit",
                "stack:manage")));
    assertFalse(actions.contains("datacenter:manage"));
    assertFalse(actions.contains("task:read"));
  }

  @Test
  void workloadOperatorExactActions() {
    assertEquals(
        Set.of(
            "vm:create",
            "vm:manage",
            "vm:edit",
            "vm:read",
            "vm:console",
            "compute_profile:read",
            "compute_profile:edit",
            "content_library:read",
            "vpc:read",
            "stack:read",
            "stack:edit",
            "stack:manage",
            "blueprint:read",
            "placement_group:read",
            "placement_group:manage",
            "tenant:datacenter:read"),
        roles.getActionsForRole(RoleRegistry.WORKLOAD_OPERATOR));
  }

  @Test
  void workloadUserExactActions() {
    assertEquals(
        Set.of(
            "vm:read",
            "vm:console",
            "compute_profile:read",
            "content_library:read",
            "vpc:read",
            "stack:read",
            "blueprint:read",
            "placement_group:read",
            "tenant:datacenter:read"),
        roles.getActionsForRole(RoleRegistry.WORKLOAD_USER));
  }

  @Test
  void workloadRolesCannotChangeNetworkTopology() {
    for (String role : List.of(RoleRegistry.WORKLOAD_OPERATOR, RoleRegistry.WORKLOAD_USER)) {
      Set<String> actions = roles.getActionsForRole(role);
      for (String mutating : MUTATING_NETWORK_OR_STACK) {
        assertFalse(actions.contains(mutating), role + " must not hold " + mutating);
      }
    }
    assertFalse(roles.getActionsForRole(RoleRegistry.WORKLOAD_USER).contains("stack:manage"));
    assertFalse(roles.getActionsForRole(RoleRegistry.WORKLOAD_USER).contains("vm:create"));
  }

  @Test
  void deployingABlueprintNeedsToReadItAndToManageStacksAndVms() {
    assertEquals(
        true,
        RoleRegistry.capabilitiesFromActions(Set.of("blueprint:read", "stack:manage", "vm:manage"))
            .get("blueprint")
            .get("deploy"));
    assertEquals(
        Map.of(
            "view",
            true,
            "manage",
            false,
            "deploy",
            false,
            "managePublished",
            false,
            "publish",
            false),
        RoleRegistry.capabilitiesFromActions(Set.of("blueprint:read", "stack:manage"))
            .get("blueprint"));
  }

  @Test
  void unknownRoleHasNoActions() {
    assertEquals(Set.of(), roles.getActionsForRole("nope"));
    assertEquals(Set.of(), roles.getActionsForRole(null));
  }

  @Test
  void networkAndStackCapabilityBucketsPerRole() {
    Map<String, Boolean> tenantAdminNetwork =
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.TENANT_ADMIN)).get("network");
    Map<String, Boolean> operatorNetwork =
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_OPERATOR)).get("network");
    Map<String, Boolean> operatorStack =
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_OPERATOR)).get("stack");
    Map<String, Boolean> userStack =
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_USER)).get("stack");

    assertEquals(
        Map.of(
            "view", true,
            "create", true,
            "update", true,
            "delete", true,
            "editContents", true,
            "manageSubnetAccess", true,
            "attach", true,
            "detach", true),
        tenantAdminNetwork);
    assertTrue(operatorNetwork.get("view"));
    assertFalse(operatorNetwork.get("create"));
    assertFalse(operatorNetwork.get("editContents"));
    assertEquals(
        Map.of("view", true, "create", true, "update", true, "delete", true), operatorStack);
    assertEquals(
        Map.of("view", true, "create", false, "update", false, "delete", false), userStack);
    assertTrue(
        roles
            .getCapabilitiesForRoles(List.of(RoleRegistry.SYSTEM_ADMIN))
            .get("stack")
            .get("create"));
  }

  @Test
  void builtInRoleIdsAreStable() {
    assertEquals(4, roles.getRoles().size());
    assertEquals(
        roles.getRoleByName(RoleRegistry.SYSTEM_ADMIN).id(),
        new RoleRegistry().getRoleByName(RoleRegistry.SYSTEM_ADMIN).id());
  }

  @Test
  void vmAndContentLibraryBucketsMirrorEndpointActions() {
    RoleRegistry roles = new RoleRegistry();
    Map<String, Boolean> userVm =
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_USER)).get("vm");
    Map<String, Boolean> userLib =
        roles.getCapabilitiesForRoles(List.of(RoleRegistry.WORKLOAD_USER)).get("contentLibrary");
    assertEquals(Boolean.TRUE, userVm.get("view"));
    assertEquals(Boolean.TRUE, userVm.get("consoleAccess"));
    for (String mutating : List.of("create", "start", "stop", "update", "delete", "attachIso")) {
      assertEquals(Boolean.FALSE, userVm.get(mutating), mutating);
    }
    assertEquals(Boolean.TRUE, userLib.get("view"));
    assertEquals(Boolean.FALSE, userLib.get("write"));

    // A custom set holding only vm:create cannot call the create endpoint (vm:manage).
    assertEquals(
        Boolean.FALSE,
        RoleRegistry.capabilitiesFromActions(Set.of("vm:create")).get("vm").get("create"));
    assertEquals(
        Boolean.TRUE,
        roles
            .getCapabilitiesForRoles(List.of(RoleRegistry.TENANT_ADMIN))
            .get("contentLibrary")
            .get("write"));
  }

  @org.junit.jupiter.api.Test
  void customRolesHaveTheAvailableActionsTheyList() {
    RoleRegistry registry = new RoleRegistry();
    registry.setCustomRoleSource(
        name ->
            name.equals("viewer")
                ? java.util.Set.of("vm:read", "plugin:gone")
                : java.util.Set.of());

    org.junit.jupiter.api.Assertions.assertEquals(
        java.util.Set.of("vm:read"), registry.getActionsForRole("viewer"));
    org.junit.jupiter.api.Assertions.assertEquals(
        java.util.Set.of(), registry.getActionsForRole("unknown"));
  }

  @org.junit.jupiter.api.Test
  void aCustomRoleCannotReplaceABuiltInRole() {
    RoleRegistry registry = new RoleRegistry();
    registry.setCustomRoleSource(name -> java.util.Set.of("provider:manage"));

    org.junit.jupiter.api.Assertions.assertFalse(
        registry.getActionsForRole(RoleRegistry.WORKLOAD_USER).contains("provider:manage"));
  }

  @Test
  void showbackBucketFollowsTheEnterpriseActions() {
    assertEquals(
        Map.of("view", false, "viewAll", true, "viewPrices", true, "managePrices", false),
        RoleRegistry.capabilitiesFromActions(Set.of("showback:read_all", "price_list:read"))
            .get("showback"));
    // Core has none of these actions, not even for its administrator.
    assertEquals(
        Map.of("view", false, "viewAll", false, "viewPrices", false, "managePrices", false),
        new RoleRegistry()
            .getCapabilitiesForRoles(List.of(RoleRegistry.SYSTEM_ADMIN))
            .get("showback"));
  }

  @Test
  void publishingBlueprintsFollowsTheEnterpriseActions() {
    var platform =
        RoleRegistry.capabilitiesFromActions(Set.of("published_blueprint:manage")).get("blueprint");
    assertEquals(true, platform.get("managePublished"));
    assertEquals(false, platform.get("publish"));
    assertEquals(
        true,
        RoleRegistry.capabilitiesFromActions(Set.of("blueprint:publish"))
            .get("blueprint")
            .get("publish"));
    // Core has none of these actions, not even for its administrator.
    var core =
        new RoleRegistry()
            .getCapabilitiesForRoles(List.of(RoleRegistry.SYSTEM_ADMIN))
            .get("blueprint");
    assertEquals(false, core.get("managePublished"));
    assertEquals(false, core.get("publish"));
  }

  @Test
  void approvalBucketFollowsTheEnterpriseActions() {
    assertEquals(
        Map.of("manageRules", false, "decideAny", true, "decide", true),
        RoleRegistry.capabilitiesFromActions(Set.of("approval:decide_any", "approval:decide"))
            .get("approval"));
    // Core has none of these actions, not even for its administrator.
    assertEquals(
        Map.of("manageRules", false, "decideAny", false, "decide", false),
        new RoleRegistry()
            .getCapabilitiesForRoles(List.of(RoleRegistry.SYSTEM_ADMIN))
            .get("approval"));
  }
}
