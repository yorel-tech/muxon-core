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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.db.model.CustomRoleEntity;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.repository.CustomRoleRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class CustomRoleServiceTest {

  private final CustomRoleRepository roles = mock(CustomRoleRepository.class);
  private final RoleBindingRepository bindings = mock(RoleBindingRepository.class);
  private final PermissionRegistry permissions = PermissionRegistry.coreOnly();
  private final CustomRoleStore store = mock(CustomRoleStore.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final CustomRoleService service =
      new CustomRoleService(
          roles,
          bindings,
          new RoleRegistry(permissions),
          permissions,
          store,
          mock(RoleAssignmentPolicy.class),
          authorization,
          mock(AuditService.class));

  @Test
  void aNewRoleIsStoredAndForgottenByTheCaches() {
    when(roles.save(any())).thenAnswer(call -> call.getArgument(0));

    CustomRoleEntity role =
        service.create(" viewer ", "Read only", "tenant_global", List.of("vm:read", "vm:read"));

    assertEquals("viewer", role.getName());
    assertEquals(RoleScopeType.TENANT_GLOBAL, role.getScopeType());
    assertEquals(Set.of("vm:read"), role.getActions());
    verify(store).forget();
    verify(authorization).evictAllUserPermissions();
  }

  @Test
  void namesInUseAreRefused() {
    assertStatus(409, () -> service.create("Tenant:Admin", null, "system", List.of("vm:read")));

    when(roles.findByNameIgnoreCase("taken")).thenReturn(Optional.of(new CustomRoleEntity()));
    assertStatus(409, () -> service.create("taken", null, "system", List.of("vm:read")));

    // A binding left behind by an earlier role must not come back to life.
    when(bindings.findByRoleName("old")).thenReturn(List.of(new RoleBindingEntity()));
    assertStatus(409, () -> service.create("old", null, "system", List.of("vm:read")));
  }

  @Test
  void badNamesScopesAndPermissionsAreRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.create("", null, "system", List.of("vm:read")));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.create("x", null, "tenant", List.of("vm:read")));
    assertThrows(
        IllegalArgumentException.class, () -> service.create("x", null, "system", List.of()));
    assertStatus(422, () -> service.create("x", null, "system", List.of("vm:fly")));
    assertStatus(422, () -> service.create("x", null, "tenant_global", List.of("provider:manage")));
    verify(roles, never()).save(any());
  }

  @Test
  void aRoleSomeoneHoldsCannotBeDeleted() {
    CustomRoleEntity role = stored();
    RoleBindingEntity binding = new RoleBindingEntity();
    when(bindings.findByRoleName(role.getName())).thenReturn(List.of(binding));

    assertStatus(409, () -> service.delete(role.getId()));
    verify(roles, never()).delete(any());

    binding.setExpiresAt(Instant.now().minusSeconds(1));
    service.delete(role.getId());
    verify(bindings).deleteAll(List.of(binding));
    verify(roles).delete(role);
  }

  @Test
  void updateReplacesThePermissionsAndKeepsWhatIsLeftOut() {
    CustomRoleEntity role = stored();
    when(roles.save(any())).thenAnswer(call -> call.getArgument(0));

    service.update(role.getId(), null, List.of("vm:manage"));

    assertEquals(Set.of("vm:manage"), role.getActions());
    assertEquals("Before", role.getDescription());
  }

  @Test
  void builtInRolesCannotBeChanged() {
    UUID builtIn = new RoleRegistry(permissions).getRoleByName("tenant:admin").id();

    assertStatus(409, () -> service.update(builtIn, "x", null));
    assertStatus(409, () -> service.delete(builtIn));
  }

  private CustomRoleEntity stored() {
    CustomRoleEntity role = new CustomRoleEntity();
    role.setId(UUID.randomUUID());
    role.setName("viewer");
    role.setDescription("Before");
    role.setScopeType(RoleScopeType.TENANT_GLOBAL);
    role.setActions(new LinkedHashSet<>(List.of("vm:read")));
    when(roles.findById(role.getId())).thenReturn(Optional.of(role));
    return role;
  }

  private static void assertStatus(int status, Runnable call) {
    ResponseStatusException e = assertThrows(ResponseStatusException.class, call::run);
    assertEquals(status, e.getStatusCode().value());
  }
}
