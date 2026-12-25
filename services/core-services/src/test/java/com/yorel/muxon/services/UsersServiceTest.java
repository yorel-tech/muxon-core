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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.RoleBindingSubjectType;
import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.api.model.OidcUserList;
import com.yorel.muxon.api.model.RoleBindingBulkCreate;
import com.yorel.muxon.api.model.RoleBindingCreateItem;
import com.yorel.muxon.api.model.RoleBindingCreateItem.SubjectTypeEnum;
import com.yorel.muxon.api.model.RoleUpdateRequest;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.Constants;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.IdentityProviderProtocol;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.OidcMetadata;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import com.yorel.muxon.services.model.OidcUserInfo;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

/** Checks that bindings are stored in the form the user_role_bindings view reads. */
class UsersServiceTest {

  private static final UUID SYSTEM_ID = UUID.fromString(Constants.SYSTEM_ID);

  private final RoleBindingRepository bindings = mock(RoleBindingRepository.class);
  private final IdpUserRepository idpUsers = mock(IdpUserRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final IdentityProviderRepository identityProviders =
      mock(IdentityProviderRepository.class);
  private final OidcUserService oidcUsers = mock(OidcUserService.class);
  private final RoleBindingAudit audit = mock(RoleBindingAudit.class);
  private final RoleAssignmentPolicy policy = mock(RoleAssignmentPolicy.class);
  private final UsersService service = new UsersService();

  private final IdpUserEntity user = new IdpUserEntity();
  private final String externalId = UUID.randomUUID().toString();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "roleBindingRepository", bindings);
    ReflectionTestUtils.setField(service, "idpUserRepository", idpUsers);
    ReflectionTestUtils.setField(service, "authorizationService", authorization);
    ReflectionTestUtils.setField(service, "identityProviderRepository", identityProviders);
    ReflectionTestUtils.setField(service, "oidcUserService", oidcUsers);
    ReflectionTestUtils.setField(service, "roleBindingAudit", audit);
    ReflectionTestUtils.setField(service, "roleAssignmentPolicy", policy);
    user.setId(UUID.randomUUID());
    user.setExternalId(externalId);
    when(idpUsers.findAll()).thenReturn(List.of(user));
    when(idpUsers.findById(user.getId())).thenReturn(Optional.of(user));
    when(bindings.saveAll(anyList())).thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void addSystemUsersBindsTheStoredUserToTheSystemScope() {
    service.addSystemUsers(request("system:admin", RoleBindingCreateItem.ScopeTypeEnum.SYSTEM));

    RoleBindingEntity saved = savedBinding();
    assertEquals(user.getId().toString(), saved.getSubjectId());
    assertEquals(SYSTEM_ID, saved.getScopeId());
    verify(authorization).evictCacheForUser(externalId);
    verify(authorization).evictCacheForExternalId(externalId);
  }

  @Test
  void addTenantUsersBindsTheStoredUserToTheTenant() {
    UUID tenantId = UUID.randomUUID();
    RoleBindingBulkCreate request =
        request("tenant:admin", RoleBindingCreateItem.ScopeTypeEnum.TENANT);
    request.getBindings().get(0).setScopeId(tenantId);

    service.addTenantUsers(tenantId, request);

    RoleBindingEntity saved = savedBinding();
    assertEquals(user.getId().toString(), saved.getSubjectId());
    assertEquals(tenantId, saved.getScopeId());
  }

  @Test
  void addingTheSameUserTwiceReusesTheBinding() {
    RoleBindingEntity existing = systemBinding();

    service.addSystemUsers(request("system:admin", RoleBindingCreateItem.ScopeTypeEnum.SYSTEM));

    assertEquals(existing.getId(), savedBinding().getId());
  }

  @Test
  void aBindingThePolicyRefusesIsNotStored() {
    doThrow(new IllegalArgumentException("Unknown role: nobody"))
        .when(policy)
        .requireAssignable(eq("nobody"), eq(RoleScopeType.SYSTEM), any());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.addSystemUsers(request("nobody", RoleBindingCreateItem.ScopeTypeEnum.SYSTEM)));

    verify(bindings, never()).saveAll(anyList());
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void ownTenantRoleNeedsAFutureExpiryWhenTheEditionAsksForIt() {
    signInAs(externalId);
    when(authorization.ownTenantRolesMustExpire(externalId)).thenReturn(true);

    assertThrows(IllegalArgumentException.class, () -> addTenantAdmin(null));
    assertThrows(
        IllegalArgumentException.class, () -> addTenantAdmin(OffsetDateTime.now().minusHours(1)));
    verify(bindings, never()).saveAll(anyList());

    addTenantAdmin(OffsetDateTime.now().plusHours(1));
    RoleBindingEntity saved = savedBinding();
    verify(audit).created(saved);
  }

  @Test
  void someoneElsesTenantRoleMayBePermanent() {
    signInAs("another-admin");
    when(authorization.ownTenantRolesMustExpire(any())).thenReturn(true);

    addTenantAdmin(null);

    RoleBindingEntity saved = savedBinding();
    verify(audit).created(saved);
  }

  @Test
  void ownTenantRoleMayBePermanentByDefault() {
    signInAs(externalId);

    addTenantAdmin(null);

    RoleBindingEntity saved = savedBinding();
    verify(audit).created(saved);
  }

  @Test
  void ownTenantRoleCannotBeMadePermanentByAnUpdate() {
    UUID tenantId = UUID.randomUUID();
    RoleBindingEntity binding = systemBinding();
    binding.setScopeType(RoleScopeType.TENANT);
    binding.setScopeId(tenantId);
    signInAs(externalId);
    when(authorization.ownTenantRolesMustExpire(externalId)).thenReturn(true);

    RoleUpdateRequest update = new RoleUpdateRequest();
    update.setRoleName("tenant:admin");

    assertThrows(
        IllegalArgumentException.class,
        () -> service.updateTenantUserRole(tenantId, user.getId(), update));
    verify(bindings, never()).save(any());
  }

  @Test
  void extendingOwnRoleRecordsThePreviousEnd() {
    UUID tenantId = UUID.randomUUID();
    Instant previousEnd = Instant.now().plusSeconds(300);
    RoleBindingEntity binding = systemBinding();
    binding.setScopeType(RoleScopeType.TENANT);
    binding.setScopeId(tenantId);
    binding.setExpiresAt(previousEnd);
    RoleBindingBulkCreate request =
        request(binding.getRoleName(), RoleBindingCreateItem.ScopeTypeEnum.TENANT);
    OffsetDateTime newEnd = previousEnd.atOffset(ZoneOffset.UTC).plusHours(1);
    request.getBindings().get(0).scopeId(tenantId).expiresAt(newEnd);

    service.addTenantUsers(tenantId, request);

    assertEquals(newEnd.toInstant(), binding.getExpiresAt());
    verify(audit).updated(binding, binding.getRoleName(), previousEnd);
  }

  @Test
  void removedRolesAreAudited() {
    RoleBindingEntity binding = systemBinding();

    service.deleteSystemUser(user.getId());

    verify(audit).deleted(binding);
  }

  private void addTenantAdmin(OffsetDateTime expiresAt) {
    UUID tenantId = UUID.randomUUID();
    RoleBindingBulkCreate request =
        request("tenant:admin", RoleBindingCreateItem.ScopeTypeEnum.TENANT);
    request.getBindings().get(0).scopeId(tenantId).expiresAt(expiresAt);
    service.addTenantUsers(tenantId, request);
  }

  private static void signInAs(String id) {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal(id, "u", List.of()), null));
  }

  @Test
  void deletingASystemUserClearsTheCachesKeyedByExternalId() {
    systemBinding();

    service.deleteSystemUser(user.getId());

    verify(authorization).evictCacheForUser(externalId);
    verify(authorization).evictCacheForExternalId(externalId);
  }

  @Test
  void aServiceAccountIsBoundByItsClientId() {
    OidcIdentityProviderEntity idp = mock(OidcIdentityProviderEntity.class);
    OidcMetadata metadata = mock(OidcMetadata.class);
    when(idp.getProtocol()).thenReturn(IdentityProviderProtocol.OIDC);
    when(idp.getOidcMetadata()).thenReturn(metadata);
    when(metadata.getClientId()).thenReturn("muxon-api");
    when(metadata.getClientSecret()).thenReturn("encrypted");
    when(identityProviders.findAll()).thenReturn(List.of(idp));
    OidcUserInfo info = new OidcUserInfo();
    info.setSub(UUID.randomUUID().toString());
    info.setPreferredUsername("service-account-muxon-ci");
    when(oidcUsers.getServiceAccount(eq("muxon-ci"), any(), any(), any())).thenReturn(info);
    when(idpUsers.save(any())).thenAnswer(call -> call.getArgument(0));

    try (MockedStatic<EncryptionUtil> encryption = mockStatic(EncryptionUtil.class)) {
      service.addSystemUsers(serviceAccountRequest("muxon-ci"));
      assertThrows(
          IllegalArgumentException.class,
          () -> service.addSystemUsers(serviceAccountRequest("no-such-client")));
    }

    ArgumentCaptor<IdpUserEntity> stored = ArgumentCaptor.forClass(IdpUserEntity.class);
    verify(idpUsers).save(stored.capture());
    RoleBindingEntity saved = savedBinding();
    assertEquals(RoleBindingSubjectType.SERVICE_ACCOUNT, saved.getSubjectType());
    assertEquals(stored.getValue().getId().toString(), saved.getSubjectId());
    verify(authorization).evictCacheForUser(info.getSub());
  }

  @Test
  void theSubjectTypeMustMatchTheAccount() {
    user.setUsername("jdoe");
    assertThrows(
        IllegalArgumentException.class,
        () -> service.addSystemUsers(serviceAccountRequest(externalId)));

    // Otherwise the account would escape the limits that apply to service accounts.
    user.setUsername("service-account-muxon-ci");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.addSystemUsers(
                request("system:admin", RoleBindingCreateItem.ScopeTypeEnum.SYSTEM)));
  }

  private RoleBindingBulkCreate serviceAccountRequest(String subjectId) {
    RoleBindingBulkCreate request =
        request("system:admin", RoleBindingCreateItem.ScopeTypeEnum.SYSTEM);
    request.getBindings().get(0).setSubjectType(SubjectTypeEnum.SERVICE_ACCOUNT);
    request.getBindings().get(0).setSubjectId(subjectId);
    return request;
  }

  private RoleBindingEntity systemBinding() {
    RoleBindingEntity binding = new RoleBindingEntity();
    binding.setId(UUID.randomUUID());
    binding.setRoleName("system:admin");
    binding.setSubjectType(RoleBindingSubjectType.USER);
    binding.setSubjectId(user.getId().toString());
    binding.setScopeType(RoleScopeType.SYSTEM);
    binding.setScopeId(SYSTEM_ID);
    binding.setCreatedAt(Instant.now());
    when(bindings.findBySubjectTypeAndSubjectId(any(), any())).thenReturn(List.of(binding));
    when(bindings.findBySubjectTypeInAndSubjectId(any(), any())).thenReturn(List.of(binding));
    return binding;
  }

  private RoleBindingBulkCreate request(
      String roleName, RoleBindingCreateItem.ScopeTypeEnum scopeType) {
    RoleBindingCreateItem item = new RoleBindingCreateItem();
    item.setRoleName(roleName);
    item.setSubjectType(RoleBindingCreateItem.SubjectTypeEnum.USER);
    item.setSubjectId(externalId);
    item.setScopeType(scopeType);
    RoleBindingBulkCreate request = new RoleBindingBulkCreate();
    request.setBindings(List.of(item));
    return request;
  }

  @SuppressWarnings("unchecked")
  private RoleBindingEntity savedBinding() {
    ArgumentCaptor<List<RoleBindingEntity>> captor = ArgumentCaptor.forClass(List.class);
    verify(bindings).saveAll(captor.capture());
    return captor.getValue().get(0);
  }

  @Test
  void groupsAreNotGivenRolesThroughTheUserEndpoints() {
    RoleBindingBulkCreate request =
        request("system:admin", RoleBindingCreateItem.ScopeTypeEnum.SYSTEM);
    request.getBindings().get(0).setSubjectType(SubjectTypeEnum.GROUP);

    assertThrows(IllegalArgumentException.class, () -> service.addSystemUsers(request));
    verify(bindings, never()).saveAll(anyList());
  }

  @Test
  void theIdentityProviderSearchesAndPagesItsUsers() {
    EncryptionUtil.setKey(Base64.getEncoder().encodeToString(new byte[32]));
    OidcIdentityProviderEntity idp = new OidcIdentityProviderEntity();
    OidcMetadata metadata = new OidcMetadata();
    metadata.setIssuerUri("http://kc/realms/muxon");
    metadata.setClientId("muxon-api");
    metadata.setClientSecret(EncryptionUtil.encrypt("secret"));
    idp.setOidcMetadata(metadata);
    UUID idpId = UUID.randomUUID();
    when(identityProviders.findById(idpId)).thenReturn(Optional.of(idp));
    when(oidcUsers.getUsers("http://kc/realms/muxon", "muxon-api", "secret", "al", 20, 10))
        .thenReturn(List.of(new OidcUserInfo()));
    when(oidcUsers.countUsers("http://kc/realms/muxon", "muxon-api", "secret", "al"))
        .thenReturn(21);

    OidcUserList page = service.listIdpUsers(idpId, 3, 10, "al");

    assertEquals(21, page.getTotal());
    assertEquals(1, page.getItems().size());
  }
}
