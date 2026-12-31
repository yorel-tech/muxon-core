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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.config.CacheConfig;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcOperations;

/** Role bindings are read once per user until they are evicted or expire. */
class AuthorizationServiceCacheTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UserPrincipal user = new UserPrincipal("ext-1", "ana", List.of());
  private final UserRoleBindingViewRepository bindings = mock(UserRoleBindingViewRepository.class);
  private final PermissionRegistry registry = PermissionRegistry.coreOnly();
  private final AuthorizationServiceImpl service =
      new AuthorizationServiceImpl(
          bindings,
          new RoleRegistry(registry),
          registry,
          new CacheConfig().authzBindingCache(300),
          new CacheChanges(mock(JdbcOperations.class)));

  @Test
  void allChecksOfAUserShareOneRead() {
    when(bindings.findByExternalId(user.id())).thenReturn(List.of(tenantAdmin(null)));

    assertTrue(service.hasAccessToTenant(user.id(), tenantId.toString()));
    assertTrue(service.isAllowedForTenant(user, "vm:manage", tenantId.toString()));
    assertFalse(service.isAllowedForTenant(user, "vm:manage", UUID.randomUUID().toString()));
    assertFalse(service.isAllowed(user, "provider:read", Scope.SYSTEM, null));
    assertTrue(service.isAllowedInAnyTenant(user, "vm:manage"));

    verify(bindings, times(1)).findByExternalId(user.id());
  }

  @Test
  void removedRoleStopsCountingAfterEviction() {
    when(bindings.findByExternalId(user.id()))
        .thenReturn(List.of(tenantAdmin(null)))
        .thenReturn(List.of());
    assertTrue(service.hasAccessToTenant(user.id(), tenantId.toString()));

    service.evictCacheForUser(user.id());

    assertFalse(service.hasAccessToTenant(user.id(), tenantId.toString()));
    assertFalse(service.isAllowedForTenant(user, "vm:manage", tenantId.toString()));
  }

  @Test
  void bindingThatExpiresWhileCachedStopsCounting() {
    UserRoleBindingViewEntity binding = tenantAdmin(Instant.now().plusSeconds(60));
    when(bindings.findByExternalId(user.id())).thenReturn(List.of(binding));
    assertTrue(service.isAllowedForTenant(user, "vm:manage", tenantId.toString()));

    binding.setExpiresAt(Instant.now().minusSeconds(1));

    assertFalse(service.isAllowedForTenant(user, "vm:manage", tenantId.toString()));
    verify(bindings, times(1)).findByExternalId(user.id());
  }

  private UserRoleBindingViewEntity tenantAdmin(Instant expiresAt) {
    UserRoleBindingViewEntity b = new UserRoleBindingViewEntity();
    b.setExternalId(user.id());
    b.setRoleName(RoleRegistry.TENANT_ADMIN);
    b.setSubjectType("USER");
    b.setScopeType("TENANT");
    b.setScopeId(tenantId);
    b.setExpiresAt(expiresAt);
    return b;
  }
}
