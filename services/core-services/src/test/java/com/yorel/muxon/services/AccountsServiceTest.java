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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.RoleBindingSubjectType;
import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.api.model.AccountCreate;
import com.yorel.muxon.api.model.AccountPassword;
import com.yorel.muxon.api.model.AccountUpdate;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class AccountsServiceTest {

  private final KeycloakAdmin keycloak = mock(KeycloakAdmin.class);
  private final RoleBindingRepository bindings = mock(RoleBindingRepository.class);
  private final UserRoleBindingViewRepository view = mock(UserRoleBindingViewRepository.class);
  private final ObjectMapper json = new ObjectMapper();
  private final CacheChanges cacheChanges = mock(CacheChanges.class);
  private final AccountsService service =
      new AccountsService(
          keycloak,
          mock(IdpUserRepository.class),
          bindings,
          view,
          mock(RoleBindingAudit.class),
          mock(AuditService.class),
          mock(AuthorizationService.class),
          mock(TransactionTemplate.class),
          cacheChanges);

  private final UUID target = UUID.randomUUID();
  private final String caller = UUID.randomUUID().toString();

  @BeforeEach
  void signIn() {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal(caller, "me", List.of()), null));
    account(target.toString(), "{\"username\": \"jdoe\"}");
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  private void account(String id, String body) {
    when(keycloak.get(Map.of(), "users", id)).thenReturn(json.readTree(body));
  }

  private static UserRoleBindingViewEntity systemRole(String name) {
    UserRoleBindingViewEntity binding = new UserRoleBindingViewEntity();
    binding.setScopeType("SYSTEM");
    binding.setRoleName(name);
    return binding;
  }

  private HttpStatus refusal(Runnable call) {
    return HttpStatus.valueOf(
        assertThrows(ResponseStatusException.class, call::run).getStatusCode().value());
  }

  private static AccountPassword password() {
    AccountPassword password = new AccountPassword();
    password.setPassword("Another-Passw0rd");
    return password;
  }

  @Test
  void aNewPasswordIsTemporaryUnlessSaidOtherwiseAndEndsSessions() {
    service.resetPassword(target, password());

    verify(keycloak)
        .put(
            Map.of("type", "password", "value", "Another-Passw0rd", "temporary", true),
            "users",
            target.toString(),
            "reset-password");
    verify(keycloak).post(Map.of(), null, "users", target.toString(), "logout");
  }

  @Test
  void directoryAccountsAreNotChanged() {
    account(target.toString(), "{\"username\": \"a\", \"federationLink\": \"x\"}");

    assertEquals(HttpStatus.CONFLICT, refusal(() -> service.resetPassword(target, password())));
    assertEquals(HttpStatus.CONFLICT, refusal(() -> service.delete(target)));
    verify(keycloak, never()).delete(any(String[].class));
  }

  @Test
  void serviceAccountsAreNotChanged() {
    account(target.toString(), "{\"username\": \"service-account-muxon-api\"}");

    assertEquals(HttpStatus.NOT_FOUND, refusal(() -> service.resetPassword(target, password())));
  }

  @Test
  void onlyAPlatformAdministratorChangesSomeoneWithAPlatformRole() {
    when(view.findByExternalId(target.toString())).thenReturn(List.of(systemRole("system:admin")));
    when(view.findByExternalId(caller)).thenReturn(List.of(systemRole("custom:helpdesk")));

    assertEquals(HttpStatus.FORBIDDEN, refusal(() -> service.resetPassword(target, password())));

    when(view.findByExternalId(caller)).thenReturn(List.of(systemRole("system:admin")));
    service.resetPassword(target, password());
  }

  @Test
  void aPlatformRoleThroughAGroupProtectsTheAccountBeforeTheFirstSignIn() {
    RoleBindingEntity mapping = new RoleBindingEntity();
    mapping.setScopeType(RoleScopeType.SYSTEM);
    mapping.setSubjectId("/platform");
    when(bindings.findBySubjectType(RoleBindingSubjectType.GROUP)).thenReturn(List.of(mapping));
    when(keycloak.get(Map.of("max", 1000), "users", target.toString(), "groups"))
        .thenReturn(json.readTree("[{\"path\": \"/platform\"}]"));

    assertEquals(HttpStatus.FORBIDDEN, refusal(() -> service.resetPassword(target, password())));
  }

  @Test
  void youCannotDisableOrDeleteYourself() {
    UUID self = UUID.fromString(caller);
    account(caller, "{\"username\": \"me\"}");
    AccountUpdate disable = new AccountUpdate();
    disable.setEnabled(false);

    assertThrows(IllegalArgumentException.class, () -> service.update(self, disable));
    assertThrows(IllegalArgumentException.class, () -> service.delete(self));
    verify(keycloak, never()).put(any(), anyString(), anyString());
  }

  @Test
  void anUpdateSendsTheWholeRecordBack() {
    account(target.toString(), "{\"username\": \"jdoe\", \"email\": \"a@b.c\"}");
    AccountUpdate change = new AccountUpdate();
    change.setFirstName("Jane");

    service.update(target, change);

    verify(keycloak)
        .put(
            json.readTree(
                "{\"username\": \"jdoe\", \"email\": \"a@b.c\", \"firstName\": \"Jane\"}"),
            "users",
            target.toString());
    verify(cacheChanges).changed(CacheChanges.ACCOUNTS, target.toString());
  }

  @Test
  void aNewAccountNeedsEveryField() {
    AccountCreate request = new AccountCreate();
    request.setUsername("jdoe");

    assertThrows(IllegalArgumentException.class, () -> service.create(request));
    verify(keycloak, never()).create(any(), any(String[].class));
  }
}
