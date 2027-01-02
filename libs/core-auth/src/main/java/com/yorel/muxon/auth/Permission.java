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
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public enum Permission {
  SYSTEM_SETTINGS(Actions.SYSTEM_SETTINGS, "Update system settings", Scope.SYSTEM),

  SYSTEM_USER_READ(Actions.SYSTEM_USER_READ, "Read system user", Scope.SYSTEM),
  SYSTEM_USER_EDIT(Actions.SYSTEM_USER_EDIT, "Edit system user", Scope.SYSTEM),
  SYSTEM_USER_MANAGE(Actions.SYSTEM_USER_MANAGE, "Manage system user", Scope.SYSTEM),

  PROVIDER_READ(Actions.PROVIDER_READ, "Read provider", Scope.SYSTEM),
  PROVIDER_EDIT(Actions.PROVIDER_EDIT, "Edit provider", Scope.SYSTEM),
  PROVIDER_MANAGE(Actions.PROVIDER_MANAGE, "Manage provider", Scope.SYSTEM),

  NODE_READ(Actions.NODE_READ, "Read hypervisor nodes", Scope.SYSTEM),
  NODE_EDIT(Actions.NODE_EDIT, "Edit hypervisor nodes", Scope.SYSTEM),
  NODE_MANAGE(Actions.NODE_MANAGE, "Manage hypervisor nodes", Scope.SYSTEM),

  NODE_CLUSTER_READ(Actions.NODE_CLUSTER_READ, "Read node clusters", Scope.SYSTEM),
  NODE_CLUSTER_EDIT(Actions.NODE_CLUSTER_EDIT, "Edit node clusters", Scope.SYSTEM),
  NODE_CLUSTER_MANAGE(Actions.NODE_CLUSTER_MANAGE, "Manage node clusters", Scope.SYSTEM),

  STORAGE_CLASS_READ(Actions.STORAGE_CLASS_READ, "Read storage classes", Scope.SYSTEM),
  STORAGE_CLASS_EDIT(Actions.STORAGE_CLASS_EDIT, "Edit storage classes", Scope.SYSTEM),
  STORAGE_CLASS_MANAGE(Actions.STORAGE_CLASS_MANAGE, "Manage storage classes", Scope.SYSTEM),

  PROVIDER_STORAGE_READ(
      Actions.PROVIDER_STORAGE_READ, "Read provider storage inventory", Scope.SYSTEM),
  PROVIDER_STORAGE_EDIT(
      Actions.PROVIDER_STORAGE_EDIT, "Sync or modify provider storage mappings", Scope.SYSTEM),

  STORAGE_OVERRIDE_READ(
      Actions.STORAGE_OVERRIDE_READ, "Read storage class overrides", Scope.SYSTEM),
  STORAGE_OVERRIDE_EDIT(
      Actions.STORAGE_OVERRIDE_EDIT, "Edit storage class overrides", Scope.SYSTEM),
  STORAGE_OVERRIDE_MANAGE(
      Actions.STORAGE_OVERRIDE_MANAGE, "Manage storage class overrides", Scope.SYSTEM),

  ROLE_READ(Actions.ROLE_READ, "Read platform roles", Scope.SYSTEM),
  ROLE_EDIT(Actions.ROLE_EDIT, "Edit platform roles", Scope.SYSTEM),
  ROLE_MANAGE(Actions.ROLE_MANAGE, "Manage platform roles", Scope.SYSTEM),

  PERMISSION_READ(Actions.PERMISSION_READ, "List permission catalog", Scope.SYSTEM),

  USER_READ(Actions.USER_READ, "Read user", Scope.TENANT),
  USER_EDIT(Actions.USER_EDIT, "Edit user", Scope.TENANT),
  USER_MANAGE(Actions.USER_MANAGE, "Manage user", Scope.TENANT),

  TENANT_READ(Actions.TENANT_READ, "Read tenant", Scope.SYSTEM),
  TENANT_READ_SETTINGS(Actions.TENANT_READ_SETTINGS, "Read tenant settings", Scope.SYSTEM),
  TENANT_EDIT(Actions.TENANT_EDIT, "Edit tenant", Scope.SYSTEM),
  TENANT_MANAGE(Actions.TENANT_MANAGE, "Manage tenant", Scope.SYSTEM),

  DATACENTER_READ(Actions.DATACENTER_READ, "Read datacenter", Scope.SYSTEM),
  DATACENTER_EDIT(Actions.DATACENTER_EDIT, "Edit datacenter", Scope.SYSTEM),
  DATACENTER_MANAGE(Actions.DATACENTER_MANAGE, "Manage datacenter", Scope.SYSTEM),

  TENANT_DATACENTER_READ(
      Actions.TENANT_DATACENTER_READ, "Read tenant datacenter grants", Scope.TENANT),

  ROLE_BINDING_READ(Actions.ROLE_BINDING_READ, "Read role bindings", Scope.SYSTEM),
  ROLE_BINDING_EDIT(Actions.ROLE_BINDING_EDIT, "Edit role bindings", Scope.SYSTEM),
  ROLE_BINDING_MANAGE(Actions.ROLE_BINDING_MANAGE, "Manage role bindings", Scope.SYSTEM),

  TENANT_SETTINGS(Actions.TENANT_SETTINGS, "Update tenant settings", Scope.TENANT),

  TENANT_ROLE_READ(Actions.TENANT_ROLE_READ, "Read tenant custom roles", Scope.TENANT),
  TENANT_ROLE_EDIT(Actions.TENANT_ROLE_EDIT, "Edit tenant custom roles", Scope.TENANT),
  TENANT_ROLE_MANAGE(Actions.TENANT_ROLE_MANAGE, "Manage tenant custom roles", Scope.TENANT),

  VM_CREATE(Actions.VM_CREATE, "Create VM", Scope.TENANT),
  VM_READ(Actions.VM_READ, "Read vm", Scope.TENANT),
  VM_EDIT(Actions.VM_EDIT, "Edit vm", Scope.TENANT),
  VM_MANAGE(Actions.VM_MANAGE, "Manage vm", Scope.TENANT),
  VM_CONSOLE(Actions.VM_CONSOLE, "View vm console", Scope.TENANT),
  VM_DELETE(Actions.VM_DELETE, "Delete vm", Scope.TENANT),

  COMPUTE_PROFILE_CREATE(Actions.COMPUTE_PROFILE_CREATE, "Create compute profile", Scope.TENANT),
  COMPUTE_PROFILE_READ(Actions.COMPUTE_PROFILE_READ, "Read compute profile", Scope.TENANT),
  COMPUTE_PROFILE_EDIT(Actions.COMPUTE_PROFILE_EDIT, "Edit compute profile", Scope.TENANT),
  COMPUTE_PROFILE_MANAGE(Actions.COMPUTE_PROFILE_MANAGE, "Manage compute profile", Scope.TENANT),

  CONTENT_LIBRARY_READ(Actions.CONTENT_LIBRARY_READ, "Read content library", Scope.TENANT),
  CONTENT_LIBRARY_WRITE(Actions.CONTENT_LIBRARY_WRITE, "Write to content library", Scope.TENANT),
  CONTENT_LIBRARY_PUBLISH_TEMPLATE(
      Actions.CONTENT_LIBRARY_PUBLISH_TEMPLATE,
      "Publish VM as template to content library",
      Scope.TENANT),

  STACK_READ(Actions.STACK_READ, "Read stacks", Scope.TENANT),
  STACK_EDIT(Actions.STACK_EDIT, "Edit stacks", Scope.TENANT),
  STACK_MANAGE(Actions.STACK_MANAGE, "Manage stacks (create/delete)", Scope.TENANT),

  BLUEPRINT_READ(Actions.BLUEPRINT_READ, "Read blueprints", Scope.TENANT),
  BLUEPRINT_MANAGE(Actions.BLUEPRINT_MANAGE, "Create, edit and delete blueprints", Scope.TENANT),

  PLACEMENT_GROUP_READ(
      Actions.PLACEMENT_GROUP_READ, "See placement groups and put VMs in them", Scope.TENANT),
  PLACEMENT_GROUP_MANAGE(
      Actions.PLACEMENT_GROUP_MANAGE, "Create, change and delete placement groups", Scope.TENANT),

  HARDWARE_TYPE_READ(
      Actions.HARDWARE_TYPE_READ,
      "See the CPU types and device types of datacenters with their servers",
      Scope.SYSTEM),
  HARDWARE_TYPE_MANAGE(
      Actions.HARDWARE_TYPE_MANAGE,
      "Create, change and delete CPU types and device types",
      Scope.SYSTEM),

  VPC_READ(Actions.VPC_READ, "Read VPCs and subnets", Scope.TENANT),
  VPC_EDIT(Actions.VPC_EDIT, "Edit VPCs and subnets", Scope.TENANT),
  VPC_MANAGE(Actions.VPC_MANAGE, "Manage VPCs (create/delete)", Scope.TENANT),

  SUBNET_RBAC_MANAGE(Actions.SUBNET_RBAC_MANAGE, "Manage subnet access bindings", Scope.TENANT),

  NETWORK_POLICY_READ(Actions.NETWORK_POLICY_READ, "Read tenant network policy", Scope.SYSTEM),
  NETWORK_POLICY_MANAGE(
      Actions.NETWORK_POLICY_MANAGE, "Manage tenant network policy", Scope.SYSTEM),

  FABRIC_NETWORK_MANAGE(Actions.FABRIC_NETWORK_MANAGE, "Manage fabric networks", Scope.SYSTEM),
  PUBLIC_IP_POOL_MANAGE(Actions.PUBLIC_IP_POOL_MANAGE, "Manage public IP pools", Scope.SYSTEM),
  NETWORK_EDGE_NODE_MANAGE(
      Actions.NETWORK_EDGE_NODE_MANAGE, "Manage network edge nodes", Scope.SYSTEM),
  DATACENTER_NETWORK_CAPABILITIES_MANAGE(
      Actions.DATACENTER_NETWORK_CAPABILITIES_MANAGE,
      "Manage datacenter network capabilities",
      Scope.SYSTEM),

  NETWORK_EDIT(
      Actions.NETWORK_EDIT,
      "Create, update and delete resources inside a VPC (subnets, routes, security groups,"
          + " gateways, floating IPs, load balancers, VPN tunnels)",
      Scope.TENANT),
  IPAM_MANAGE(Actions.IPAM_MANAGE, "Manage IPAM prefix delegations", Scope.TENANT),
  NETWORK_OPERATION_READ(
      Actions.NETWORK_OPERATION_READ, "Read provider network operations", Scope.SYSTEM),
  NETWORK_OPERATION_RECONCILE(
      Actions.NETWORK_OPERATION_RECONCILE, "Reconcile provider network operations", Scope.SYSTEM),

  TASK_READ(Actions.TASK_READ, "Read orchestration tasks across all tenants", Scope.SYSTEM),
  TASK_MANAGE(Actions.TASK_MANAGE, "Create and cancel orchestration tasks", Scope.SYSTEM),

  PLUGIN_READ(Actions.PLUGIN_READ, "Read plugin registry", Scope.SYSTEM),
  PLUGIN_MANAGE(Actions.PLUGIN_MANAGE, "Register, activate, and manage plugins", Scope.SYSTEM);

  private static final UUID NAMESPACE = UUID.fromString("696e6672-6f6e-636f-7265-111111111111");
  private static final Map<UUID, Permission> PERMISSION_BY_ID = new HashMap<>();

  private final String action;
  private final String description;
  private final Scope scope;
  private final UUID id;

  static {
    for (Permission permission : values()) {
      PERMISSION_BY_ID.put(permission.id, permission);
    }
  }

  Permission(String action, String description, Scope scope) {
    this.action = action;
    this.description = description;
    this.scope = scope;
    this.id = generateDeterministicId(action);
  }

  public String getAction() {
    return action;
  }

  public String getDescription() {
    return description;
  }

  public Scope getScope() {
    return scope;
  }

  public UUID getId() {
    return id;
  }

  public static Permission fromAction(String action) {
    for (Permission permission : values()) {
      if (permission.action.equals(action)) {
        return permission;
      }
    }
    return null;
  }

  public static Permission fromId(UUID id) {
    return PERMISSION_BY_ID.get(id);
  }

  private static UUID generateDeterministicId(String action) {
    return UuidUtils.generateUuid5(NAMESPACE, action);
  }

  /**
   * Compile-time constants for every core action, for use in authorization annotations such as
   * {@code @RequiresPermission(Permission.Actions.VM_READ)}.
   */
  public static final class Actions {
    private Actions() {}

    public static final String SYSTEM_SETTINGS = "system:settings";
    public static final String SYSTEM_USER_READ = "system:user:read";
    public static final String SYSTEM_USER_EDIT = "system:user:edit";
    public static final String SYSTEM_USER_MANAGE = "system:user:manage";
    public static final String PROVIDER_READ = "provider:read";
    public static final String PROVIDER_EDIT = "provider:edit";
    public static final String PROVIDER_MANAGE = "provider:manage";
    public static final String NODE_READ = "node:read";
    public static final String NODE_EDIT = "node:edit";
    public static final String NODE_MANAGE = "node:manage";
    public static final String NODE_CLUSTER_READ = "node_cluster:read";
    public static final String NODE_CLUSTER_EDIT = "node_cluster:edit";
    public static final String NODE_CLUSTER_MANAGE = "node_cluster:manage";
    public static final String STORAGE_CLASS_READ = "storage_class:read";
    public static final String STORAGE_CLASS_EDIT = "storage_class:edit";
    public static final String STORAGE_CLASS_MANAGE = "storage_class:manage";
    public static final String PROVIDER_STORAGE_READ = "provider_storage:read";
    public static final String PROVIDER_STORAGE_EDIT = "provider_storage:edit";
    public static final String STORAGE_OVERRIDE_READ = "storage_override:read";
    public static final String STORAGE_OVERRIDE_EDIT = "storage_override:edit";
    public static final String STORAGE_OVERRIDE_MANAGE = "storage_override:manage";
    public static final String ROLE_READ = "role:read";
    public static final String ROLE_EDIT = "role:edit";
    public static final String ROLE_MANAGE = "role:manage";
    public static final String PERMISSION_READ = "permission:read";
    public static final String USER_READ = "user:read";
    public static final String USER_EDIT = "user:edit";
    public static final String USER_MANAGE = "user:manage";
    public static final String TENANT_READ = "tenant:read";
    public static final String TENANT_READ_SETTINGS = "tenant:read-settings";
    public static final String TENANT_EDIT = "tenant:edit";
    public static final String TENANT_MANAGE = "tenant:manage";
    public static final String DATACENTER_READ = "datacenter:read";
    public static final String DATACENTER_EDIT = "datacenter:edit";
    public static final String DATACENTER_MANAGE = "datacenter:manage";
    public static final String TENANT_DATACENTER_READ = "tenant:datacenter:read";
    public static final String ROLE_BINDING_READ = "role_binding:read";
    public static final String ROLE_BINDING_EDIT = "role_binding:edit";
    public static final String ROLE_BINDING_MANAGE = "role_binding:manage";
    public static final String TENANT_SETTINGS = "tenant:settings";
    public static final String TENANT_ROLE_READ = "tenant_role:read";
    public static final String TENANT_ROLE_EDIT = "tenant_role:edit";
    public static final String TENANT_ROLE_MANAGE = "tenant_role:manage";
    public static final String VM_CREATE = "vm:create";
    public static final String VM_READ = "vm:read";
    public static final String VM_EDIT = "vm:edit";
    public static final String VM_MANAGE = "vm:manage";
    public static final String VM_CONSOLE = "vm:console";
    public static final String VM_DELETE = "vm:delete";
    public static final String COMPUTE_PROFILE_CREATE = "compute_profile:create";
    public static final String COMPUTE_PROFILE_READ = "compute_profile:read";
    public static final String COMPUTE_PROFILE_EDIT = "compute_profile:edit";
    public static final String COMPUTE_PROFILE_MANAGE = "compute_profile:manage";
    public static final String CONTENT_LIBRARY_READ = "content_library:read";
    public static final String CONTENT_LIBRARY_WRITE = "content_library:write";
    public static final String CONTENT_LIBRARY_PUBLISH_TEMPLATE =
        "content_library:publish_template";
    public static final String STACK_READ = "stack:read";
    public static final String STACK_EDIT = "stack:edit";
    public static final String STACK_MANAGE = "stack:manage";
    public static final String BLUEPRINT_READ = "blueprint:read";
    public static final String BLUEPRINT_MANAGE = "blueprint:manage";

    public static final String PLACEMENT_GROUP_READ = "placement_group:read";
    public static final String PLACEMENT_GROUP_MANAGE = "placement_group:manage";
    public static final String HARDWARE_TYPE_READ = "hardware_type:read";
    public static final String HARDWARE_TYPE_MANAGE = "hardware_type:manage";
    public static final String VPC_READ = "vpc:read";
    public static final String VPC_EDIT = "vpc:edit";
    public static final String VPC_MANAGE = "vpc:manage";
    public static final String SUBNET_RBAC_MANAGE = "subnet_rbac:manage";
    public static final String NETWORK_POLICY_READ = "network_policy:read";
    public static final String NETWORK_POLICY_MANAGE = "network_policy:manage";
    public static final String FABRIC_NETWORK_MANAGE = "fabric_network:manage";
    public static final String PUBLIC_IP_POOL_MANAGE = "public_ip_pool:manage";
    public static final String NETWORK_EDGE_NODE_MANAGE = "network_edge_node:manage";
    public static final String DATACENTER_NETWORK_CAPABILITIES_MANAGE =
        "datacenter_network_capabilities:manage";
    public static final String NETWORK_EDIT = "network:edit";
    public static final String IPAM_MANAGE = "ipam:manage";
    public static final String NETWORK_OPERATION_READ = "network_operation:read";
    public static final String NETWORK_OPERATION_RECONCILE = "network_operation:reconcile";
    public static final String TASK_READ = "task:read";
    public static final String TASK_MANAGE = "task:manage";
    public static final String PLUGIN_READ = "plugin:read";
    public static final String PLUGIN_MANAGE = "plugin:manage";
  }

  public enum Scope {
    SYSTEM,
    TENANT,
    TENANT_GLOBAL
  }
}
