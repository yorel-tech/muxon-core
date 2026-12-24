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
package com.yorel.muxon.services;

import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.CustomRoleEntity;
import com.yorel.muxon.db.repository.CustomRoleRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Which roles a caller may give. Nobody but a system administrator can hand out more than they
 * hold, so a custom role that manages users cannot be used to become an administrator.
 */
@Component
public class RoleAssignmentPolicy {

  private final RoleRegistry roleRegistry;
  private final PermissionRegistry permissionRegistry;
  private final CustomRoleRepository customRoles;
  private final AuthorizationService authorizationService;
  private final UserRoleBindingViewRepository bindings;

  public RoleAssignmentPolicy(
      RoleRegistry roleRegistry,
      PermissionRegistry permissionRegistry,
      CustomRoleRepository customRoles,
      AuthorizationService authorizationService,
      UserRoleBindingViewRepository bindings) {
    this.roleRegistry = roleRegistry;
    this.permissionRegistry = permissionRegistry;
    this.customRoles = customRoles;
    this.authorizationService = authorizationService;
    this.bindings = bindings;
  }

  /**
   * Checks a binding before it is stored.
   *
   * @throws IllegalArgumentException if the role does not exist or does not fit the scope
   * @throws ResponseStatusException 403 if the role holds actions the caller does not
   */
  public void requireAssignable(String roleName, RoleScopeType scopeType, UUID scopeId) {
    if (roleName == null || roleName.isBlank()) {
      throw new IllegalArgumentException("roleName is required");
    }
    Collection<String> actions;
    if (roleRegistry.getRoleByName(roleName) != null) {
      actions = roleRegistry.getActionsForRole(roleName);
    } else {
      CustomRoleEntity role =
          customRoles
              .findByNameIgnoreCase(roleName)
              // Permission checks match the name exactly.
              .filter(r -> r.getName().equals(roleName))
              .orElseThrow(() -> new IllegalArgumentException("Unknown role: " + roleName));
      if ((role.getScopeType() == RoleScopeType.SYSTEM) != (scopeType == RoleScopeType.SYSTEM)) {
        throw new IllegalArgumentException(
            role.getScopeType() == RoleScopeType.SYSTEM
                ? roleName + " is a system role and cannot be given in a tenant"
                : roleName + " is a tenant role and cannot be given at system scope");
      }
      actions = role.getActions();
    }
    requireHolds(actions, scopeType, scopeId);
  }

  /**
   * Refuses a caller who does not hold every one of these actions in the given scope. System
   * administrators are not limited. Calls without a signed-in user are internal.
   */
  public void requireHolds(Collection<String> actions, RoleScopeType scopeType, UUID scopeId) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !(auth.getPrincipal() instanceof UserPrincipal caller)) {
      return;
    }
    if (isSystemAdmin(caller)) {
      return;
    }
    for (String action : actions) {
      // A system action given in a tenant has no effect, so it needs no holder.
      if (scopeType != RoleScopeType.SYSTEM
          && permissionRegistry.scopeOf(action).orElse(null) == Permission.Scope.SYSTEM) {
        continue;
      }
      boolean held =
          scopeType == RoleScopeType.TENANT
              ? authorizationService.isAllowedForTenant(caller, action, String.valueOf(scopeId))
              : authorizationService.isAllowed(caller, action, Scope.SYSTEM, null);
      if (!held) {
        throw new ResponseStatusException(
            HttpStatus.FORBIDDEN, "You cannot give a permission you do not have: " + action);
      }
    }
  }

  private boolean isSystemAdmin(UserPrincipal caller) {
    Instant now = Instant.now();
    return bindings.findByExternalId(caller.id()).stream()
        .anyMatch(
            b ->
                RoleRegistry.SYSTEM_ADMIN.equals(b.getRoleName())
                    && "SYSTEM".equalsIgnoreCase(b.getScopeType())
                    && (b.getExpiresAt() == null || b.getExpiresAt().isAfter(now)));
  }
}
