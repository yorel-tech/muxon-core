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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.api.model.DirectorySettings;
import com.yorel.muxon.api.model.GroupMappingCreate;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.repository.IdpUserGroupRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class DirectoryServiceTest {

  private static final String PROVIDER_TYPE = "org.keycloak.storage.UserStorageProvider";

  private final KeycloakAdmin keycloak = mock(KeycloakAdmin.class);
  private final RoleBindingRepository bindings = mock(RoleBindingRepository.class);
  private final TenantRepository tenants = mock(TenantRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final ObjectMapper json = new ObjectMapper();
  private final RoleAssignmentPolicy policy = mock(RoleAssignmentPolicy.class);
  private final DirectoryService service =
      new DirectoryService(
          keycloak,
          bindings,
          mock(IdpUserGroupRepository.class),
          mock(IdpUserRepository.class),
          tenants,
          new RoleRegistry(),
          mock(RoleBindingAudit.class),
          mock(AuditService.class),
          authorization,
          mock(GroupMembershipSync.class),
          mock(TransactionTemplate.class),
          policy);

  @BeforeEach
  void noDirectory() {
    components("[]");
    when(keycloak.get(Map.of())).thenReturn(json.readTree("{\"id\": \"realm\"}"));
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  private void components(String body) {
    when(keycloak.get(Map.of("type", PROVIDER_TYPE), "components")).thenReturn(json.readTree(body));
  }

  private void connected() {
    components(
        "[{\"id\": \"p1\", \"providerId\": \"ldap\", \"config\": {\"vendor\": [\"ad\"],"
            + " \"connectionUrl\": [\"ldaps://dc\"]}}]");
    when(keycloak.get(
            Map.of("parent", "p1", "type", "org.keycloak.storage.ldap.mappers.LDAPStorageMapper"),
            "components"))
        .thenReturn(json.readTree("[]"));
  }

  private static DirectorySettings settings(String url, String password) {
    DirectorySettings settings = new DirectorySettings();
    settings.setType(DirectorySettings.TypeEnum.ACTIVE_DIRECTORY);
    settings.setConnectionUrl(url);
    settings.setBindDn("cn=svc,dc=x");
    settings.setUsersDn("ou=people,dc=x");
    settings.setBindPassword(password);
    return settings;
  }

  @Test
  @SuppressWarnings("unchecked")
  void activeDirectoryIsConnectedReadOnlyAndUncached() {
    when(keycloak.create(any(), any(String[].class))).thenReturn("p1");
    components("[]");
    when(keycloak.get(
            Map.of("parent", "p1", "type", "org.keycloak.storage.ldap.mappers.LDAPStorageMapper"),
            "components"))
        .thenReturn(json.readTree("[]"));

    service.save(settings("ldaps://dc", "pw"));

    ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
    verify(keycloak).create(sent.capture(), any(String[].class));
    Map<String, Object> config =
        (Map<String, Object>) ((Map<String, Object>) sent.getValue()).get("config");
    assertEquals(List.of("ad"), config.get("vendor"));
    assertEquals(List.of("sAMAccountName"), config.get("usernameLDAPAttribute"));
    assertEquals(List.of("objectGUID"), config.get("uuidLDAPAttribute"));
    assertEquals(List.of("READ_ONLY"), config.get("editMode"));
    assertEquals(List.of("NO_CACHE"), config.get("cachePolicy"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void theFirstNameIsReadFromTheGivenName() {
    when(keycloak.create(any(), any(String[].class))).thenReturn("p1");
    when(keycloak.get(
            Map.of("parent", "p1", "type", "org.keycloak.storage.ldap.mappers.LDAPStorageMapper"),
            "components"))
        .thenReturn(
            json.readTree(
                "[{\"id\": \"m1\", \"name\": \"first name\", \"providerId\":"
                    + " \"user-attribute-ldap-mapper\", \"config\": {\"ldap.attribute\": [\"cn\"],"
                    + " \"user.model.attribute\": [\"firstName\"]}}]"));

    service.save(settings("ldaps://dc", "pw"));

    ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
    verify(keycloak).put(sent.capture(), any(String[].class));
    Map<String, Object> config =
        (Map<String, Object>) ((Map<String, Object>) sent.getValue()).get("config");
    assertEquals(List.of("givenName"), config.get("ldap.attribute"));
    assertEquals(List.of("firstName"), config.get("user.model.attribute"));
  }

  @Test
  void theStoredPasswordIsNotSentToAnotherServer() {
    connected();

    assertThrows(
        IllegalArgumentException.class, () -> service.test(settings("ldaps://evil", null)));
    verify(keycloak, never()).post(any(), any(), any(String[].class));
  }

  @Test
  void addressAndFilterAreChecked() {
    assertThrows(IllegalArgumentException.class, () -> service.save(settings("http://dc", "pw")));
    DirectorySettings filtered = settings("ldap://dc", "pw");
    filtered.setUserFilter("objectClass=user");
    assertThrows(IllegalArgumentException.class, () -> service.save(filtered));
  }

  @Test
  void aPlatformRoleCannotBeGivenInATenant() {
    connected();
    when(keycloak.get(Map.of(), "group-by-path", "g"))
        .thenReturn(json.readTree("{\"path\": \"/g\"}"));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.createMapping(mapping("system:admin", UUID.randomUUID())));
  }

  @Test
  void anAdministratorCannotGiveTheirOwnGroupAPermanentTenantRole() {
    connected();
    String caller = UUID.randomUUID().toString();
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal(caller, "me", List.of()), null));
    UUID tenant = UUID.randomUUID();
    when(tenants.existsById(tenant)).thenReturn(true);
    when(authorization.ownTenantRolesMustExpire(caller)).thenReturn(true);
    when(keycloak.get(Map.of(), "group-by-path", "g"))
        .thenReturn(json.readTree("{\"path\": \"/g\"}"));
    when(keycloak.get(Map.of("max", 1000), "users", caller, "groups"))
        .thenReturn(json.readTree("[{\"path\": \"/g\"}]"));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.createMapping(mapping("tenant:admin", tenant)));
    verify(bindings, never()).save(any());
  }

  @Test
  void aGroupIsNotGivenMoreThanTheCallerHolds() {
    connected();
    when(keycloak.get(Map.of(), "group-by-path", "g"))
        .thenReturn(json.readTree("{\"path\": \"/g\"}"));
    UUID tenant = UUID.randomUUID();
    when(tenants.existsById(tenant)).thenReturn(true);
    doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN))
        .when(policy)
        .requireAssignable("tenant:admin", RoleScopeType.TENANT, tenant);

    assertThrows(
        ResponseStatusException.class,
        () -> service.createMapping(mapping("tenant:admin", tenant)));
    verify(bindings, never()).save(any());
  }

  private static GroupMappingCreate mapping(String role, UUID tenant) {
    GroupMappingCreate request = new GroupMappingCreate();
    request.setGroup("/g");
    request.setRoleName(role);
    request.setScopeType(GroupMappingCreate.ScopeTypeEnum.TENANT);
    request.setTenantId(tenant);
    return request;
  }
}
