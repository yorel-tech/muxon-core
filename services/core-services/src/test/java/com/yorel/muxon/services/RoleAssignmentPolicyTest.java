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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.config.CacheConfig;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.CustomRoleEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.CustomRoleRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

/** Nobody but a system administrator can give more than they hold. */
class RoleAssignmentPolicyTest {

  private static final String CALLER = "caller";

  private final UUID tenantId = UUID.randomUUID();
  private final PermissionRegistry permissions = PermissionRegistry.coreOnly();
  private final RoleRegistry roles = new RoleRegistry(permissions);
  private final CustomRoleRepository customRoles = mock(CustomRoleRepository.class);
  private final UserRoleBindingViewRepository bindings = mock(UserRoleBindingViewRepository.class);
  private final RoleAssignmentPolicy policy =
      new RoleAssignmentPolicy(
          roles,
          permissions,
          customRoles,
          new AuthorizationServiceImpl(
              bindings,
              roles,
              permissions,
              new CacheConfig().authzBindingCache(300),
              mock(CacheChanges.class)),
          bindings);

  @BeforeEach
  void signIn() {
    custom("helpdesk", RoleScopeType.TENANT_GLOBAL, "user:read", "user:manage", "vm:read");
    custom("auditor", RoleScopeType.SYSTEM, "node:read");
    roles.setCustomRoleSource(
        name ->
            customRoles
                .findByNameIgnoreCase(name)
                .map(CustomRoleEntity::getActions)
                .orElse(Set.of()));
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal(CALLER, "c", List.of()), null));
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void aDelegatedUserManagerCannotMakeAnAdministrator() {
    holds("helpdesk", "TENANT", tenantId);

    ResponseStatusException refused =
        assertThrows(
            ResponseStatusException.class,
            () -> policy.requireAssignable("tenant:admin", RoleScopeType.TENANT, tenantId));

    assertEquals(403, refused.getStatusCode().value());
  }

  @Test
  void aDelegatedUserManagerCanGiveTheirOwnRoleInTheirTenantOnly() {
    holds("helpdesk", "TENANT", tenantId);

    assertDoesNotThrow(() -> policy.requireAssignable("helpdesk", RoleScopeType.TENANT, tenantId));
    assertThrows(
        ResponseStatusException.class,
        () -> policy.requireAssignable("helpdesk", RoleScopeType.TENANT, UUID.randomUUID()));
  }

  @Test
  void aSystemAdministratorCanGiveAnyRole() {
    holds("system:admin", "SYSTEM", null);

    assertDoesNotThrow(
        () -> policy.requireAssignable("tenant:admin", RoleScopeType.TENANT, tenantId));
    assertDoesNotThrow(() -> policy.requireAssignable("auditor", RoleScopeType.SYSTEM, null));
  }

  @Test
  void unknownRolesAndWrongScopesAreRejected() {
    holds("system:admin", "SYSTEM", null);

    assertThrows(
        IllegalArgumentException.class,
        () -> policy.requireAssignable("nobody", RoleScopeType.SYSTEM, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> policy.requireAssignable("auditor", RoleScopeType.TENANT, tenantId));
    assertThrows(
        IllegalArgumentException.class,
        () -> policy.requireAssignable("helpdesk", RoleScopeType.SYSTEM, null));
  }

  private void custom(String name, RoleScopeType scope, String... actions) {
    CustomRoleEntity role = new CustomRoleEntity();
    role.setName(name);
    role.setScopeType(scope);
    role.setActions(Set.of(actions));
    when(customRoles.findByNameIgnoreCase(name)).thenReturn(Optional.of(role));
  }

  private void holds(String roleName, String scopeType, UUID scopeId) {
    UserRoleBindingViewEntity b = new UserRoleBindingViewEntity();
    b.setExternalId(CALLER);
    b.setRoleName(roleName);
    b.setSubjectType("USER");
    b.setScopeType(scopeType);
    b.setScopeId(scopeId);
    when(bindings.findByExternalId(any())).thenReturn(List.of(b));
  }
}
