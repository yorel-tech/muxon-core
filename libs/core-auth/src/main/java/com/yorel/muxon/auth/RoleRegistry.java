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

import com.yorel.muxon.common.UuidUtils;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Built-in roles and their permissions.
 *
 * <p>{@code system:admin} holds every available action in the {@link PermissionRegistry}, and
 * {@code tenant:admin} every available tenant-scoped action, so actions added later by core, the
 * enterprise edition or plugins are covered without editing this class. The workload roles have
 * fixed action lists.
 */
@Component
public class RoleRegistry {
  // Keep stable across releases; used only for deterministic role IDs.
  private static final UUID ROLE_NAMESPACE =
      UUID.fromString("696e6672-6f6e-636f-7265-222222222222");

  public static final String SYSTEM_ADMIN = "system:admin";
  public static final String TENANT_ADMIN = "tenant:admin";
  public static final String WORKLOAD_OPERATOR = "workload:operator";
  public static final String WORKLOAD_USER = "workload:user";

  public record Role(
      UUID id, String name, String description, String scopeType, boolean immutable) {}

  private static final Map<String, Role> ROLES_BY_NAME;
  private static final Map<String, List<Permission>> FIXED_PERMISSIONS;

  static {
    Map<String, Role> roles = new LinkedHashMap<>();
    roles.put(SYSTEM_ADMIN, role(SYSTEM_ADMIN, "Platform Administrator", "system"));
    roles.put(TENANT_ADMIN, role(TENANT_ADMIN, "Tenant Administrator", "tenant_global"));
    roles.put(WORKLOAD_OPERATOR, role(WORKLOAD_OPERATOR, "Workload Operator", "tenant_global"));
    roles.put(WORKLOAD_USER, role(WORKLOAD_USER, "Workload User", "tenant_global"));
    ROLES_BY_NAME = Collections.unmodifiableMap(roles);

    Map<String, List<Permission>> fixed = new LinkedHashMap<>();
    fixed.put(
        WORKLOAD_OPERATOR,
        List.of(
            Permission.VM_CREATE,
            Permission.VM_MANAGE,
            Permission.VM_EDIT,
            Permission.VM_READ,
            Permission.VM_CONSOLE,
            Permission.COMPUTE_PROFILE_READ,
            Permission.COMPUTE_PROFILE_EDIT,
            Permission.CONTENT_LIBRARY_READ,
            Permission.VPC_READ,
            Permission.STACK_READ,
            Permission.STACK_EDIT,
            Permission.STACK_MANAGE,
            Permission.BLUEPRINT_READ,
            Permission.PLACEMENT_GROUP_READ,
            Permission.PLACEMENT_GROUP_MANAGE,
            Permission.TENANT_DATACENTER_READ));
    fixed.put(
        WORKLOAD_USER,
        List.of(
            Permission.VM_READ,
            Permission.VM_CONSOLE,
            Permission.COMPUTE_PROFILE_READ,
            Permission.CONTENT_LIBRARY_READ,
            Permission.VPC_READ,
            Permission.STACK_READ,
            Permission.BLUEPRINT_READ,
            Permission.PLACEMENT_GROUP_READ,
            Permission.TENANT_DATACENTER_READ));
    FIXED_PERMISSIONS = Collections.unmodifiableMap(fixed);
  }

  /** Actions of the enterprise edition that the workload roles have where they exist. */
  private static final Map<String, Set<String>> EDITION_ACTIONS =
      Map.of(
          WORKLOAD_OPERATOR, Set.of("backup:read", "backup:create"),
          WORKLOAD_USER, Set.of("backup:read"));

  private final PermissionRegistry permissionRegistry;

  private CustomRoleSource customRoles = roleName -> Set.of();

  /** Uses a registry holding only the core actions. */
  public RoleRegistry() {
    this(PermissionRegistry.coreOnly());
  }

  @org.springframework.beans.factory.annotation.Autowired
  public RoleRegistry(PermissionRegistry permissionRegistry) {
    this.permissionRegistry = Objects.requireNonNull(permissionRegistry);
  }

  /** Makes the custom roles of this deployment known to {@link #getActionsForRole}. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setCustomRoleSource(CustomRoleSource customRoles) {
    this.customRoles = Objects.requireNonNull(customRoles);
  }

  private static Role role(String name, String description, String scopeType) {
    return new Role(
        UuidUtils.generateUuid5(ROLE_NAMESPACE, name), name, description, scopeType, true);
  }

  private static boolean isTenantScope(Permission.Scope scope) {
    return scope == Permission.Scope.TENANT || scope == Permission.Scope.TENANT_GLOBAL;
  }

  public List<Role> getRoles() {
    return List.copyOf(ROLES_BY_NAME.values());
  }

  public Role getRoleByName(String roleName) {
    return ROLES_BY_NAME.get(roleName);
  }

  /** Core permissions of a built-in role (actions contributed by other sources are excluded). */
  public List<Permission> getPermissionsForRole(String roleName) {
    if (roleName == null) {
      return List.of();
    }
    return switch (roleName) {
      case SYSTEM_ADMIN -> List.of(Permission.values());
      case TENANT_ADMIN ->
          java.util.Arrays.stream(Permission.values())
              .filter(p -> isTenantScope(p.getScope()))
              .toList();
      default -> FIXED_PERMISSIONS.getOrDefault(roleName, List.of());
    };
  }

  /**
   * All available actions of a built-in role, including enterprise and plugin actions for the admin
   * roles. A custom role has the available actions it lists. Returns an empty set for unknown
   * names.
   */
  public Set<String> getActionsForRole(String roleName) {
    if (roleName == null) {
      return Set.of();
    }
    return switch (roleName) {
      case SYSTEM_ADMIN -> permissionRegistry.availableActions();
      case TENANT_ADMIN ->
          permissionRegistry.all().stream()
              .filter(d -> isTenantScope(d.scope()))
              .map(PermissionDefinition::action)
              .filter(permissionRegistry::isAvailable)
              .collect(Collectors.toUnmodifiableSet());
      case WORKLOAD_OPERATOR, WORKLOAD_USER ->
          Stream.of(
                  FIXED_PERMISSIONS.get(roleName).stream().map(Permission::getAction),
                  EDITION_ACTIONS.get(roleName).stream().filter(permissionRegistry::isAvailable),
                  permissionRegistry.actionsGivenTo(roleName).stream())
              .flatMap(actions -> actions)
              .collect(Collectors.toUnmodifiableSet());
      default ->
          customRoles.actionsOf(roleName).stream()
              .filter(permissionRegistry::isAvailable)
              .collect(Collectors.toUnmodifiableSet());
    };
  }

  public Map<String, Map<String, Boolean>> getCapabilitiesForRoles(Collection<String> roleNames) {
    Set<String> actions =
        roleNames.stream()
            .flatMap(rn -> getActionsForRole(rn).stream())
            .collect(Collectors.toSet());

    return capabilitiesFromActions(actions);
  }

  private static boolean any(Set<String> actions, String... required) {
    for (String r : required) {
      if (actions.contains(r)) {
        return true;
      }
    }
    return false;
  }

  /** Capability buckets the web console uses to show or hide controls. */
  public static Map<String, Map<String, Boolean>> capabilitiesFromActions(Set<String> actions) {
    Map<String, Map<String, Boolean>> out = new LinkedHashMap<>();

    out.put(
        "infra",
        Map.of(
            "view", any(actions, "node:read", "node_cluster:read", "datacenter:read"),
            "manage", any(actions, "node:manage", "provider:manage", "datacenter:manage")));

    // Each flag mirrors the action the matching VM endpoint requires.
    out.put(
        "vm",
        Map.ofEntries(
            Map.entry("create", actions.contains("vm:manage")),
            Map.entry("start", actions.contains("vm:manage")),
            Map.entry("stop", actions.contains("vm:manage")),
            Map.entry("update", actions.contains("vm:edit")),
            Map.entry("delete", actions.contains("vm:manage")),
            Map.entry("view", actions.contains("vm:read")),
            Map.entry("consoleAccess", actions.contains("vm:console")),
            Map.entry("attachIso", actions.contains("vm:manage")),
            Map.entry("publishTemplate", actions.contains("content_library:publish_template")),
            Map.entry("resize", actions.contains("vm:manage")),
            Map.entry("snapshot", actions.contains("vm:manage"))));

    out.put(
        "contentLibrary",
        Map.of(
            "view", actions.contains("content_library:read"),
            "write", actions.contains("content_library:write")));

    out.put(
        "user",
        Map.of(
            "view", actions.contains("user:read"),
            "manage", actions.contains("user:manage")));

    // Reserved for future: core currently has no container-specific permissions.
    out.put(
        "container",
        Map.of(
            "deploy", false,
            "update", false,
            "delete", false,
            "view", false));

    out.put(
        "network",
        Map.of(
            "view", actions.contains("vpc:read"),
            "create", actions.contains("vpc:manage"),
            "update", any(actions, "vpc:edit", "network:edit"),
            "delete", actions.contains("vpc:manage"),
            "editContents", actions.contains("network:edit"),
            "manageSubnetAccess", actions.contains("subnet_rbac:manage"),
            "attach", actions.contains("vm:manage"),
            "detach", actions.contains("vm:manage")));

    out.put(
        "stack",
        Map.of(
            "view", actions.contains("stack:read"),
            "create", actions.contains("stack:manage"),
            "update", actions.contains("stack:edit"),
            "delete", actions.contains("stack:manage")));

    out.put(
        "blueprint",
        Map.of(
            "view", actions.contains("blueprint:read"),
            "manage", actions.contains("blueprint:manage"),
            "deploy", actions.containsAll(Set.of("blueprint:read", "stack:manage", "vm:manage")),
            "managePublished", actions.contains("published_blueprint:manage"),
            "publish", actions.contains("blueprint:publish")));

    out.put(
        "storage",
        Map.of(
            "create", false,
            "attach", actions.contains("vm:manage"),
            "detach", actions.contains("vm:manage"),
            "view", any(actions, "storage_class:read", "provider_storage:read")));

    // Nexus-only today; OSS returns false for these.
    out.put(
        "project",
        Map.of(
            "view", false,
            "update", false,
            "delete", false,
            "manageMembers", false));

    // Actions of the enterprise edition; OSS returns false for these.
    out.put(
        "showback",
        Map.of(
            "view", actions.contains("showback:read"),
            "viewAll", actions.contains("showback:read_all"),
            "viewPrices", actions.contains("price_list:read"),
            "managePrices", actions.contains("price_list:manage")));

    out.put(
        "approval",
        Map.of(
            "manageRules", actions.contains("approval_rules:manage"),
            "decideAny", actions.contains("approval:decide_any"),
            "decide", actions.contains("approval:decide")));

    out.put(
        "backup",
        Map.of(
            "managePolicies", actions.contains("backup_policy:manage"),
            "view", actions.contains("backup:read"),
            "create", actions.contains("backup:create"),
            "manage", actions.contains("backup:manage"),
            "restore", actions.contains("backup:restore")));

    // Groups, hardware types and moves are in Core, policies in the enterprise edition.
    out.put(
        "placement",
        Map.of(
            "viewGroups", actions.contains("placement_group:read"),
            "manageGroups", actions.contains("placement_group:manage"),
            "viewPolicies", actions.contains("placement_policy:read"),
            "managePolicies", actions.contains("placement_policy:manage"),
            "viewHardware", actions.contains("hardware_type:read"),
            "manageHardware", actions.contains("hardware_type:manage"),
            "moveVms", actions.contains("datacenter:manage")));

    out.put(
        "orchestration",
        Map.of(
            "executeTask", any(actions, "vm:create", "vm:manage"),
            "retryTask", any(actions, "vm:create", "vm:manage"),
            "cancelTask", actions.contains("vm:manage"),
            "viewTasks", true));

    return out;
  }
}
