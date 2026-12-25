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
package com.yorel.muxon.controllers;

import com.yorel.muxon.api.RolesApi;
import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.api.model.PermissionInfo;
import com.yorel.muxon.api.model.PermissionList;
import com.yorel.muxon.api.model.Role;
import com.yorel.muxon.api.model.RoleCreate;
import com.yorel.muxon.api.model.RoleList;
import com.yorel.muxon.api.model.RoleUpdate;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.PermissionDefinition;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.db.model.CustomRoleEntity;
import com.yorel.muxon.services.CustomRoleService;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RolesController implements RolesApi {

  private static final String SYSTEM_SCOPE = "system";

  private final RoleRegistry roleRegistry;
  private final PermissionRegistry permissionRegistry;
  private final CustomRoleService customRoles;

  public RolesController(
      RoleRegistry roleRegistry,
      PermissionRegistry permissionRegistry,
      CustomRoleService customRoles) {
    this.roleRegistry = roleRegistry;
    this.permissionRegistry = permissionRegistry;
    this.customRoles = customRoles;
  }

  @Override
  @RequiresPermission(Permission.Actions.ROLE_READ)
  public ResponseEntity<RoleList> listRoles() {
    return ResponseEntity.ok(list(allRoles().toList()));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_ROLE_READ)
  public ResponseEntity<RoleList> listTenantRoles(UUID tenantId) {
    // Every built-in role, and the custom roles that can be given in a tenant.
    return ResponseEntity.ok(
        list(
            allRoles()
                .filter(r -> r.getImmutable() || !SYSTEM_SCOPE.equals(r.getScopeType()))
                .toList()));
  }

  @Override
  @RequiresPermission(Permission.Actions.ROLE_READ)
  public ResponseEntity<Role> getRole(UUID roleId) {
    return ResponseEntity.ok(
        roleRegistry.getRoles().stream()
            .filter(r -> r.id().equals(roleId))
            .findFirst()
            .map(this::map)
            .orElseGet(() -> map(customRoles.get(roleId))));
  }

  @Override
  @RequiresPermission(Permission.Actions.ROLE_MANAGE)
  public ResponseEntity<Role> createRole(RoleCreate request) {
    CustomRoleEntity created =
        customRoles.create(
            request.getName(),
            request.getDescription(),
            request.getScopeType(),
            request.getPermissions());
    return ResponseEntity.status(201).body(map(created));
  }

  @Override
  @RequiresPermission(Permission.Actions.ROLE_MANAGE)
  public ResponseEntity<Role> updateRole(UUID roleId, RoleUpdate request) {
    // The generated list is empty when the field is left out, and a role cannot be empty anyway.
    List<String> permissions = request.getPermissions();
    return ResponseEntity.ok(
        map(
            customRoles.update(
                roleId,
                request.getDescription(),
                permissions == null || permissions.isEmpty() ? null : permissions)));
  }

  @Override
  @RequiresPermission(Permission.Actions.ROLE_MANAGE)
  public ResponseEntity<Void> deleteRole(UUID roleId) {
    customRoles.delete(roleId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.PERMISSION_READ)
  public ResponseEntity<PermissionList> listPermissions() {
    List<PermissionInfo> items =
        permissionRegistry.all().stream()
            .filter(d -> permissionRegistry.isAvailable(d.action()))
            .sorted(Comparator.comparing(PermissionDefinition::action))
            .map(
                d -> {
                  PermissionInfo info = new PermissionInfo();
                  info.setAction(d.action());
                  info.setDescription(d.description());
                  info.setScope(d.scope().name().toLowerCase(Locale.ROOT));
                  return info;
                })
            .toList();
    PermissionList result = new PermissionList();
    result.setItems(items);
    result.setTotal(items.size());
    return ResponseEntity.ok(result);
  }

  private Stream<Role> allRoles() {
    return Stream.concat(
        roleRegistry.getRoles().stream().map(this::map),
        customRoles.list().stream().map(this::map));
  }

  private static RoleList list(List<Role> roles) {
    RoleList result = new RoleList();
    result.setItems(roles);
    result.setTotal(roles.size());
    return result;
  }

  private Role map(RoleRegistry.Role r) {
    Role api = new Role();
    api.setId(r.id());
    api.setName(r.name());
    api.setDescription(r.description());
    api.setScopeType(r.scopeType());
    api.setImmutable(r.immutable());
    api.setPermissions(roleRegistry.getActionsForRole(r.name()).stream().sorted().toList());
    return api;
  }

  private Role map(CustomRoleEntity r) {
    Role api = new Role();
    api.setId(r.getId());
    api.setName(r.getName());
    api.setDescription(r.getDescription());
    api.setScopeType(
        r.getScopeType() == RoleScopeType.SYSTEM
            ? SYSTEM_SCOPE
            : r.getScopeType().name().toLowerCase(Locale.ROOT));
    api.setImmutable(false);
    api.setPermissions(
        r.getActions().stream().filter(permissionRegistry::isAvailable).sorted().toList());
    return api;
  }
}
