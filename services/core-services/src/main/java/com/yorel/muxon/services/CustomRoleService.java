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
import com.yorel.muxon.db.model.CustomRoleEntity;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.repository.CustomRoleRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/** Creating, changing and deleting custom roles. */
@Service
public class CustomRoleService {

  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ._:-]{0,63}");

  private final CustomRoleRepository roles;
  private final RoleBindingRepository bindings;
  private final RoleRegistry roleRegistry;
  private final PermissionRegistry permissionRegistry;
  private final CustomRoleStore store;
  private final RoleAssignmentPolicy policy;
  private final AuthorizationService authorizationService;
  private final AuditService auditService;

  public CustomRoleService(
      CustomRoleRepository roles,
      RoleBindingRepository bindings,
      RoleRegistry roleRegistry,
      PermissionRegistry permissionRegistry,
      CustomRoleStore store,
      RoleAssignmentPolicy policy,
      AuthorizationService authorizationService,
      AuditService auditService) {
    this.roles = roles;
    this.bindings = bindings;
    this.roleRegistry = roleRegistry;
    this.permissionRegistry = permissionRegistry;
    this.store = store;
    this.policy = policy;
    this.authorizationService = authorizationService;
    this.auditService = auditService;
  }

  public List<CustomRoleEntity> list() {
    return roles.findAll().stream()
        .sorted(Comparator.comparing(CustomRoleEntity::getName, String.CASE_INSENSITIVE_ORDER))
        .toList();
  }

  public CustomRoleEntity get(UUID roleId) {
    return roles
        .findById(roleId)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found: " + roleId));
  }

  @Transactional
  public CustomRoleEntity create(
      String name, String description, String scopeType, List<String> actions) {
    String trimmed = name == null ? "" : name.trim();
    if (!NAME.matcher(trimmed).matches()) {
      throw new IllegalArgumentException(
          "A role name has 1 to 64 letters, digits, spaces or . _ : - and starts with a letter or"
              + " digit");
    }
    boolean builtIn =
        roleRegistry.getRoles().stream().anyMatch(r -> r.name().equalsIgnoreCase(trimmed));
    // A binding may still name a role that no longer exists, and must not come back to life.
    if (builtIn
        || roles.findByNameIgnoreCase(trimmed).isPresent()
        || !bindings.findByRoleName(trimmed).isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "The role name is already in use: " + trimmed);
    }
    RoleScopeType scope = parseScope(scopeType);

    CustomRoleEntity role = new CustomRoleEntity();
    role.setId(UUID.randomUUID());
    role.setName(trimmed);
    role.setDescription(description);
    role.setScopeType(scope);
    role.setActions(validActions(scope, actions));
    role.setCreatedAt(Instant.now());
    role.setUpdatedAt(role.getCreatedAt());
    policy.requireHolds(role.getActions(), scope, null);
    CustomRoleEntity saved = roles.save(role);
    changed("role:create", saved);
    return saved;
  }

  /** A null description or list of actions leaves that part as it is. */
  @Transactional
  public CustomRoleEntity update(UUID roleId, String description, List<String> actions) {
    CustomRoleEntity role = requireCustom(roleId);
    policy.requireHolds(role.getActions(), role.getScopeType(), null);
    if (description != null) {
      role.setDescription(description);
    }
    if (actions != null) {
      Set<String> replacement = validActions(role.getScopeType(), actions);
      policy.requireHolds(replacement, role.getScopeType(), null);
      role.getActions().retainAll(replacement);
      role.getActions().addAll(replacement);
    }
    role.setUpdatedAt(Instant.now());
    CustomRoleEntity saved = roles.save(role);
    changed("role:update", saved);
    return saved;
  }

  @Transactional
  public void delete(UUID roleId) {
    CustomRoleEntity role = requireCustom(roleId);
    policy.requireHolds(role.getActions(), role.getScopeType(), null);
    Instant now = Instant.now();
    List<RoleBindingEntity> held = bindings.findByRoleName(role.getName());
    if (held.stream().anyMatch(b -> b.getExpiresAt() == null || b.getExpiresAt().isAfter(now))) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Remove the role from everyone who holds it first");
    }
    bindings.deleteAll(held);
    roles.delete(role);
    changed("role:delete", role);
  }

  private CustomRoleEntity requireCustom(UUID roleId) {
    if (roleRegistry.getRoles().stream().anyMatch(r -> r.id().equals(roleId))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Built-in roles cannot be changed");
    }
    return get(roleId);
  }

  private static RoleScopeType parseScope(String scopeType) {
    if ("system".equalsIgnoreCase(scopeType)) {
      return RoleScopeType.SYSTEM;
    }
    if ("tenant_global".equalsIgnoreCase(scopeType)) {
      return RoleScopeType.TENANT_GLOBAL;
    }
    throw new IllegalArgumentException("scopeType must be system or tenant_global");
  }

  private Set<String> validActions(RoleScopeType scope, List<String> actions) {
    if (actions == null || actions.isEmpty()) {
      throw new IllegalArgumentException("A role needs at least one permission");
    }
    Set<String> result = new LinkedHashSet<>();
    for (String action : actions) {
      Permission.Scope actionScope =
          action == null ? null : permissionRegistry.scopeOf(action).orElse(null);
      if (actionScope == null) {
        throw new ResponseStatusException(
            HttpStatus.UNPROCESSABLE_ENTITY, "Unknown permission action: " + action);
      }
      if (scope != RoleScopeType.SYSTEM && actionScope == Permission.Scope.SYSTEM) {
        throw new ResponseStatusException(
            HttpStatus.UNPROCESSABLE_ENTITY, "A tenant role cannot hold " + action);
      }
      result.add(action);
    }
    return result;
  }

  private void changed(String auditAction, CustomRoleEntity role) {
    auditService.logAction(
        auditAction,
        role.getId(),
        Map.of("name", role.getName(), "permissions", List.copyOf(role.getActions())));
    // Forgetting before the commit would let another request cache the old actions again.
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      forget();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            forget();
          }
        });
  }

  private void forget() {
    store.forget();
    authorizationService.evictAllUserPermissions();
  }
}
