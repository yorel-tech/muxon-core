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

import java.util.List;
import java.util.Set;

public interface AuthorizationService {
  /**
   * Check if the user has the given permission for the whole platform. Roles bound to a single
   * tenant do not count.
   */
  boolean isAllowed(UserPrincipal user, String action, Scope resourceScope, Object resource);

  /**
   * Check if the user has the given permission in at least one tenant, or for the whole platform.
   * This does not say which tenant, so the caller must check the tenant that owns the resource.
   */
  default boolean isAllowedInAnyTenant(UserPrincipal user, String action) {
    return isAllowed(user, action, Scope.SYSTEM, null);
  }

  /**
   * Check if the user has the given permission within the specified tenant (only role bindings
   * scoped to that tenant are considered).
   */
  boolean isAllowedForTenant(UserPrincipal user, String action, String tenantId);

  /**
   * All available actions the user's roles grant within the specified tenant. Policies outside the
   * roles are not consulted, so this is for showing or hiding controls, not for enforcement. An
   * edition that does not implement it reports none.
   */
  default Set<String> getActionsForTenant(UserPrincipal user, String tenantId) {
    return Set.of();
  }

  /**
   * True if this user may take a tenant role for themselves only with an expiry date. Editions that
   * limit what a system role covers inside a tenant use it to keep such access temporary.
   */
  default boolean ownTenantRolesMustExpire(String externalId) {
    return false;
  }

  /** Return list of tenantIds the externalId is a member of. */
  List<String> getTenantsForExternalId(String externalId);

  /** Return true if externalId has access to tenantId. */
  boolean hasAccessToTenant(String externalId, String tenantId);

  /** Evict tenant cache for a subject (call this on membership changes). */
  void evictCacheForExternalId(String externalId);

  /** Evict permission cache for a user. */
  void evictCacheForUser(String userId);

  /** Evict all user permission caches. */
  void evictAllUserPermissions();
}
