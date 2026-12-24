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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.AuditLogEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.AuditLogRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.services.TenantAccessService.RoleChange;
import com.yorel.muxon.services.TenantAccessService.TemporaryRole;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class TenantAccessServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UserPrincipal CALLER = new UserPrincipal("ext-admin", "admin", List.of());

  private final UserRoleBindingViewRepository bindings = mock(UserRoleBindingViewRepository.class);
  private final AuditLogRepository auditLogs = mock(AuditLogRepository.class);
  private final IdpUserRepository idpUsers = mock(IdpUserRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final TenantAccessService service =
      new TenantAccessService(
          bindings,
          auditLogs,
          idpUsers,
          new RoleRegistry(),
          authorization,
          JsonMapper.builder().build());

  @Test
  void listsOnlyOwnRolesInThisTenantThatEnd() {
    Instant soon = Instant.now().plusSeconds(600);
    List<UserRoleBindingViewEntity> held =
        List.of(
            binding("tenant:admin", "TENANT", TENANT, soon.plusSeconds(600)),
            binding("workload:operator", "TENANT", TENANT, soon),
            binding("workload:user", "TENANT", TENANT, null),
            binding("workload:user", "TENANT", UUID.randomUUID(), soon),
            binding("system:admin", "SYSTEM", TENANT, soon));
    when(bindings.findByExternalId("ext-admin")).thenReturn(held);

    List<TemporaryRole> roles = service.temporaryRolesOf(CALLER, TENANT);

    assertEquals(
        List.of("Workload Operator", "Tenant Administrator"),
        roles.stream().map(TemporaryRole::roleDescription).toList());
    assertTrue(roles.get(0).secondsLeft() > 590 && roles.get(0).secondsLeft() <= 601);
  }

  @Test
  void onlySystemAdministratorsOfALimitingEditionCanExtend() {
    List<UserRoleBindingViewEntity> held =
        List.of(binding("workload:operator", "TENANT", TENANT, Instant.now().plusSeconds(600)));
    when(bindings.findByExternalId("ext-admin")).thenReturn(held);
    when(authorization.isAllowedForTenant(any(), eq("user:manage"), eq(TENANT.toString())))
        .thenReturn(true);

    assertFalse(service.temporaryRolesOf(CALLER, TENANT).get(0).canExtend());

    when(authorization.ownTenantRolesMustExpire("ext-admin")).thenReturn(true);
    assertTrue(service.temporaryRolesOf(CALLER, TENANT).get(0).canExtend());
  }

  @Test
  void namesThePeopleInARoleChange() {
    IdpUserEntity admin = user("Asha Rao", "asha");
    IdpUserEntity ana = user(null, "ana");
    AuditLogEntity own = entry("role_binding:create", admin, admin.getId());
    AuditLogEntity other = entry("role_binding:delete", admin, ana.getId());
    AuditLogEntity orphan = entry("role_binding:create", null, UUID.randomUUID());
    when(auditLogs.findByTenant_IdAndActionStartingWithOrderByCreatedAtDesc(
            eq(TENANT), eq("role_binding:"), any()))
        .thenReturn(List.of(own, other, orphan));
    when(idpUsers.findAllById(any())).thenReturn(List.of(admin, ana));

    List<RoleChange> changes = service.roleChanges(TENANT, 10);

    assertEquals("create", changes.get(0).change());
    assertEquals("Asha Rao", changes.get(0).actorName());
    assertTrue(changes.get(0).ownRole());
    assertEquals("Workload Operator", changes.get(0).roleDescription());
    assertEquals(Instant.parse("2026-12-24T10:00:00Z"), changes.get(0).expiresAt());
    assertEquals("ana", changes.get(1).subjectName());
    assertFalse(changes.get(1).ownRole());
    assertNull(changes.get(2).actorName());
  }

  private static UserRoleBindingViewEntity binding(
      String role, String scopeType, UUID scopeId, Instant expiresAt) {
    UserRoleBindingViewEntity binding = mock(UserRoleBindingViewEntity.class);
    when(binding.getRoleName()).thenReturn(role);
    when(binding.getScopeType()).thenReturn(scopeType);
    when(binding.getScopeId()).thenReturn(scopeId);
    when(binding.getExpiresAt()).thenReturn(expiresAt);
    return binding;
  }

  private static IdpUserEntity user(String displayName, String username) {
    IdpUserEntity user = new IdpUserEntity();
    user.setId(UUID.randomUUID());
    user.setDisplayName(displayName);
    user.setUsername(username);
    return user;
  }

  private static AuditLogEntity entry(String action, IdpUserEntity actor, UUID subjectId) {
    AuditLogEntity entry = new AuditLogEntity();
    entry.setId(UUID.randomUUID());
    entry.setAction(action);
    entry.setActorUser(actor);
    entry.setCreatedAt(Instant.now());
    entry.setPayload(
        """
        {"data": {"roleName": "workload:operator", "subjectId": "%s", "expiresAt": "2026-12-24T10:00:00Z"}}
        """
            .formatted(subjectId));
    return entry;
  }
}
