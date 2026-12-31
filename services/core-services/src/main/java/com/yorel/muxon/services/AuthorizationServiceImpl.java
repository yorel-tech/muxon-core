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

import com.github.benmanes.caffeine.cache.Cache;
import com.yorel.muxon.api.enums.RoleBindingSubjectType;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service("authorizationService")
public class AuthorizationServiceImpl implements AuthorizationService {

  private final UserRoleBindingViewRepository userRoleRepo;
  private final RoleRegistry roleRegistry;
  private final PermissionRegistry permissionRegistry;
  private final Cache<String, List<UserRoleBindingViewEntity>> bindingCache;
  private final CacheChanges cacheChanges;

  public AuthorizationServiceImpl(
      UserRoleBindingViewRepository tenantUserRepository,
      RoleRegistry roleRegistry,
      PermissionRegistry permissionRegistry,
      Cache<String, List<UserRoleBindingViewEntity>> bindingCache,
      CacheChanges cacheChanges) {
    this.userRoleRepo = tenantUserRepository;
    this.roleRegistry = roleRegistry;
    this.permissionRegistry = permissionRegistry;
    this.bindingCache = bindingCache;
    this.cacheChanges = cacheChanges;
    cacheChanges.onChange(CacheChanges.ROLE_BINDINGS, this::forget);
  }

  /**
   * The role bindings that apply now. Every permission and membership check reads them, so they are
   * cached per user. A binding can expire while it is cached, so that is checked on each read.
   */
  private List<UserRoleBindingViewEntity> bindingsOf(String externalId) {
    Instant now = Instant.now();
    return bindingCache.get(externalId, userRoleRepo::findByExternalId).stream()
        .filter(b -> b.getExpiresAt() == null || b.getExpiresAt().isAfter(now))
        .toList();
  }

  @Override
  public List<String> getTenantsForExternalId(String externalId) {
    return bindingsOf(externalId).stream()
        .map(UserRoleBindingViewEntity::getScopeId)
        .filter(Objects::nonNull)
        .map(UUID::toString)
        .distinct()
        .collect(Collectors.toList());
  }

  @Override
  public boolean hasAccessToTenant(String externalId, String tenantId) {
    UUID tid;
    try {
      tid = UUID.fromString(tenantId);
    } catch (IllegalArgumentException e) {
      return false;
    }
    return bindingsOf(externalId).stream().anyMatch(b -> bindingAppliesToTenant(b, tid));
  }

  /**
   * True if this role binding grants access to APIs under the given tenant: explicit tenant
   * membership, a tenant-global template role, or a system (platform) role.
   */
  private static boolean bindingAppliesToTenant(UserRoleBindingViewEntity b, UUID tenantUuid) {
    String st = b.getScopeType();
    if (st == null) {
      return false;
    }
    return switch (st.toUpperCase(Locale.ROOT)) {
      case "SYSTEM", "TENANT_GLOBAL" -> true;
      case "TENANT" -> tenantUuid.equals(b.getScopeId());
      default -> false;
    };
  }

  @Override
  public void evictCacheForExternalId(String externalId) {
    cacheChanges.changed(CacheChanges.ROLE_BINDINGS, externalId);
  }

  /** Actions of all the user's roles, in whichever tenant they apply. */
  public List<String> getCachedPermissions(UserPrincipal user) {
    List<UserRoleBindingViewEntity> userBindings = bindingsOf(user.id());
    if (userBindings.isEmpty()) {
      return List.of();
    }

    return userBindings.stream()
        .filter(b -> !isServiceAccountTenantBinding(b))
        .map(UserRoleBindingViewEntity::getRoleName)
        .filter(Objects::nonNull)
        .flatMap(roleName -> roleRegistry.getActionsForRole(roleName).stream())
        .distinct()
        .collect(Collectors.toList());
  }

  /**
   * A role bound to a service account in a tenant counts only on that tenant's paths, also where
   * {@link com.yorel.muxon.auth.AllowsTenantRoles} admits the tenant roles of users.
   */
  private static boolean isServiceAccountTenantBinding(UserRoleBindingViewEntity b) {
    return RoleBindingSubjectType.SERVICE_ACCOUNT.name().equalsIgnoreCase(b.getSubjectType())
        && "TENANT".equalsIgnoreCase(b.getScopeType());
  }

  @Override
  public void evictCacheForUser(String userId) {
    cacheChanges.changed(CacheChanges.ROLE_BINDINGS, userId);
  }

  @Override
  public void evictAllUserPermissions() {
    cacheChanges.changedAll(CacheChanges.ROLE_BINDINGS);
  }

  private void forget(String externalId) {
    if (externalId == null) {
      bindingCache.invalidateAll();
    } else {
      bindingCache.invalidate(externalId);
    }
  }

  @Override
  public boolean isAllowed(
      UserPrincipal user, String action, Scope resourceScope, Object resource) {
    Permission.Scope actionScope = permissionRegistry.scopeOf(action).orElse(null);
    if (actionScope == null || !permissionRegistry.isAvailable(action)) {
      return false; // unknown or unavailable actions are always denied
    }
    // A role bound to one tenant never counts here: nothing says the resource is in that tenant.
    // System-scoped actions also exclude roles bound to all tenants.
    boolean allTenantRolesCount = actionScope != Permission.Scope.SYSTEM;
    return getPlatformBindingActions(user, allTenantRolesCount).stream()
        .anyMatch(p -> matchesPermissionPattern(p, action));
  }

  @Override
  public boolean isAllowedInAnyTenant(UserPrincipal user, String action) {
    if (permissionRegistry.scopeOf(action).orElse(null) == Permission.Scope.SYSTEM) {
      return isAllowed(user, action, Scope.SYSTEM, null);
    }
    return permissionRegistry.isAvailable(action)
        && getCachedPermissions(user).stream().anyMatch(p -> matchesPermissionPattern(p, action));
  }

  private List<String> getPlatformBindingActions(UserPrincipal user, boolean allTenantRolesCount) {
    return bindingsOf(user.id()).stream()
        .filter(
            b ->
                "SYSTEM".equalsIgnoreCase(b.getScopeType())
                    || (allTenantRolesCount && "TENANT_GLOBAL".equalsIgnoreCase(b.getScopeType())))
        .map(UserRoleBindingViewEntity::getRoleName)
        .filter(Objects::nonNull)
        .flatMap(rn -> roleRegistry.getActionsForRole(rn).stream())
        .distinct()
        .collect(Collectors.toList());
  }

  @Override
  public boolean isAllowedForTenant(UserPrincipal user, String action, String tenantId) {
    if (tenantId == null || tenantId.isBlank()) {
      return isAllowed(user, action, Scope.SYSTEM, null);
    }
    if (!permissionRegistry.isAvailable(action)) {
      return false;
    }
    if (permissionRegistry.scopeOf(action).orElse(null) == Permission.Scope.SYSTEM) {
      // System actions are granted only by system bindings, also on tenant paths.
      return isAllowed(user, action, Scope.SYSTEM, null);
    }
    List<String> perms = getEffectivePermissionActionsForTenant(user, tenantId);
    return perms.stream().anyMatch(p -> matchesPermissionPattern(p, action));
  }

  @Override
  public Set<String> getActionsForTenant(UserPrincipal user, String tenantId) {
    List<String> tenantPerms = getEffectivePermissionActionsForTenant(user, tenantId);
    List<String> systemPerms = getPlatformBindingActions(user, false);
    return permissionRegistry.availableActions().stream()
        .filter(
            action -> {
              boolean systemAction =
                  permissionRegistry.scopeOf(action).orElse(null) == Permission.Scope.SYSTEM;
              return (systemAction ? systemPerms : tenantPerms)
                  .stream().anyMatch(p -> matchesPermissionPattern(p, action));
            })
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * Permissions effective for requests scoped to a tenant: roles bound to that tenant, plus
   * tenant-global template roles and system (platform) roles.
   */
  private List<String> getEffectivePermissionActionsForTenant(UserPrincipal user, String tenantId) {
    UUID tenantUuid;
    try {
      tenantUuid = UUID.fromString(tenantId);
    } catch (IllegalArgumentException e) {
      return List.of();
    }
    List<UserRoleBindingViewEntity> bindings = bindingsOf(user.id());
    List<String> roleNames =
        bindings.stream()
            .filter(b -> bindingAppliesToTenant(b, tenantUuid))
            .map(UserRoleBindingViewEntity::getRoleName)
            .filter(Objects::nonNull)
            .distinct()
            .collect(Collectors.toList());
    if (roleNames.isEmpty()) {
      return List.of();
    }
    return roleNames.stream()
        .flatMap(rn -> roleRegistry.getActionsForRole(rn).stream())
        .distinct()
        .collect(Collectors.toList());
  }

  private boolean matchesPermissionPattern(String pattern, String action) {
    // pattern may contain wildcard '*'
    // convert to regex: escape regex chars except *, replace * -> .*
    String escaped = Pattern.quote(pattern).replace("\\*", ".*");
    return Pattern.compile("^" + escaped + "$").matcher(action).matches();
  }
}
