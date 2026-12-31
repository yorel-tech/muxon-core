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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.RoleBindingSubjectType;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.IdpUserGroupEntity;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import com.yorel.muxon.db.repository.IdpUserGroupRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

class GroupMembershipSyncTest {

  private final KeycloakAdmin keycloak = mock(KeycloakAdmin.class);
  private final RoleBindingRepository bindings = mock(RoleBindingRepository.class);
  private final IdpUserRepository users = mock(IdpUserRepository.class);
  private final IdpUserGroupRepository groups = mock(IdpUserGroupRepository.class);
  private final IdentityProviderRepository providers = mock(IdentityProviderRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final TransactionTemplate transaction = mock(TransactionTemplate.class);
  private final ObjectMapper json = new ObjectMapper();
  private GroupMembershipSync sync;

  private final String externalId = UUID.randomUUID().toString();

  @BeforeEach
  void setUp() {
    sync =
        new GroupMembershipSync(
            keycloak,
            bindings,
            users,
            groups,
            providers,
            authorization,
            transaction,
            new CacheChanges(mock(JdbcOperations.class)),
            300);
    when(transaction.execute(any()))
        .thenAnswer(call -> call.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    RoleBindingEntity mapping = new RoleBindingEntity();
    mapping.setSubjectId("/admins");
    when(bindings.existsBySubjectType(RoleBindingSubjectType.GROUP)).thenReturn(true);
    when(bindings.findBySubjectType(RoleBindingSubjectType.GROUP)).thenReturn(List.of(mapping));
    when(providers.findSystemProvider()).thenReturn(List.of(new OidcIdentityProviderEntity()));
    when(users.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  private Jwt token(String username, Instant issuedAt) {
    return Jwt.withTokenValue("t")
        .header("alg", "none")
        .subject(externalId)
        .issuedAt(issuedAt)
        .claim("preferred_username", username)
        .build();
  }

  private void memberOf(String body) {
    when(keycloak.get(Map.of("max", 1000), "users", externalId, "groups"))
        .thenReturn(json.readTree(body));
  }

  private void verifyLookups(int count) {
    verify(keycloak, times(count)).get(Map.of("max", 1000), "users", externalId, "groups");
  }

  @Test
  @SuppressWarnings("unchecked")
  void aMemberOfAMappedGroupGetsARecordAndTheMembership() {
    memberOf("[{\"path\": \"/admins\"}]");

    sync.sync(token("alice", Instant.now()));

    ArgumentCaptor<List<IdpUserGroupEntity>> saved = ArgumentCaptor.forClass(List.class);
    verify(groups).saveAll(saved.capture());
    assertEquals("/admins", saved.getValue().get(0).getGroupName());
    verify(authorization).evictCacheForUser(externalId);
  }

  @Test
  void someoneWhoGetsNothingFromAGroupGetsNoRecord() {
    memberOf("[{\"path\": \"/others\"}]");

    sync.sync(token("bob", Instant.now()));

    verify(users, never()).save(any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void aLeftGroupIsRemoved() {
    IdpUserEntity user = new IdpUserEntity();
    user.setId(UUID.randomUUID());
    when(users.findByExternalId(externalId)).thenReturn(List.of(user));
    when(groups.findByIdpUserId(user.getId()))
        .thenReturn(List.of(new IdpUserGroupEntity(user.getId(), "/admins")));
    memberOf("[]");

    sync.sync(token("alice", Instant.now()));

    ArgumentCaptor<List<IdpUserGroupEntity>> removed = ArgumentCaptor.forClass(List.class);
    verify(groups).deleteAll(removed.capture());
    assertEquals(1, removed.getValue().size());
  }

  @Test
  @SuppressWarnings("unchecked")
  void aRequestWithoutATokenOfTheProviderAlsoDropsALeftGroup() {
    IdpUserEntity user = new IdpUserEntity();
    user.setId(UUID.randomUUID());
    when(users.findByExternalId(externalId)).thenReturn(List.of(user));
    when(groups.findByIdpUserId(user.getId()))
        .thenReturn(List.of(new IdpUserGroupEntity(user.getId(), "/admins")));
    memberOf("[]");

    sync.refresh(externalId);
    sync.refresh(externalId);

    verifyLookups(1);
    ArgumentCaptor<List<IdpUserGroupEntity>> removed = ArgumentCaptor.forClass(List.class);
    verify(groups).deleteAll(removed.capture());
    assertEquals(1, removed.getValue().size());
    // A sign-in token is still looked up afterwards.
    sync.sync(token("alice", Instant.now()));
    verifyLookups(2);
  }

  @Test
  void eachNewTokenIsLookedUpOnce() {
    memberOf("[]");
    Instant first = Instant.now();

    sync.sync(token("alice", first));
    sync.sync(token("alice", first));
    verifyLookups(1);

    sync.sync(token("alice", first.plusSeconds(1)));
    verifyLookups(2);

    sync.forgetAll();
    sync.sync(token("alice", first.plusSeconds(1)));
    verifyLookups(3);
  }

  @Test
  void aFailedLookupIsTriedAgainAndDoesNotFailTheRequest() {
    when(keycloak.get(Map.of("max", 1000), "users", externalId, "groups"))
        .thenThrow(new IllegalStateException("down"));
    Jwt token = token("alice", Instant.now());

    sync.sync(token);
    sync.sync(token);

    verifyLookups(2);
  }

  @Test
  void nothingIsAskedWithoutGroupRolesOrForServiceAccounts() {
    sync.sync(token("service-account-ci", Instant.now()));
    when(bindings.existsBySubjectType(RoleBindingSubjectType.GROUP)).thenReturn(false);
    sync.sync(token("alice", Instant.now()));

    verify(keycloak, never()).get(any(), anyString(), anyString(), anyString());
  }
}
