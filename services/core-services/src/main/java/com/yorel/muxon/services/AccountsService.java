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

import com.yorel.muxon.api.enums.RoleBindingSubjectType;
import com.yorel.muxon.api.model.Account;
import com.yorel.muxon.api.model.AccountCreate;
import com.yorel.muxon.api.model.AccountList;
import com.yorel.muxon.api.model.AccountPassword;
import com.yorel.muxon.api.model.AccountUpdate;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Accounts in the identity provider. Local accounts are created and managed here; accounts read
 * from a directory are only listed, because the directory owns them.
 */
@Service
public class AccountsService {

  private final KeycloakAdmin keycloak;
  private final IdpUserRepository idpUsers;
  private final RoleBindingRepository roleBindings;
  private final UserRoleBindingViewRepository roleBindingView;
  private final RoleBindingAudit roleBindingAudit;
  private final AuditService auditService;
  private final AuthorizationService authorizationService;
  private final TransactionTemplate transaction;
  private final CacheChanges cacheChanges;

  public AccountsService(
      KeycloakAdmin keycloak,
      IdpUserRepository idpUsers,
      RoleBindingRepository roleBindings,
      UserRoleBindingViewRepository roleBindingView,
      RoleBindingAudit roleBindingAudit,
      AuditService auditService,
      AuthorizationService authorizationService,
      TransactionTemplate transaction,
      CacheChanges cacheChanges) {
    this.keycloak = keycloak;
    this.idpUsers = idpUsers;
    this.roleBindings = roleBindings;
    this.roleBindingView = roleBindingView;
    this.roleBindingAudit = roleBindingAudit;
    this.auditService = auditService;
    this.authorizationService = authorizationService;
    this.transaction = transaction;
    this.cacheChanges = cacheChanges;
  }

  public AccountList list(String query, int page, int perPage) {
    Map<String, Object> search = new LinkedHashMap<>();
    if (query != null && !query.isBlank()) {
      search.put("search", query.trim());
    }
    int total = keycloak.get(search, "users", "count").asInt();
    search.put("first", (page - 1) * perPage);
    search.put("max", perPage);
    search.put("briefRepresentation", false);
    List<Account> items = new ArrayList<>();
    for (JsonNode user : keycloak.get(search, "users")) {
      items.add(toAccount(user));
    }
    AccountList result = new AccountList();
    result.setItems(items);
    result.setTotal(total);
    result.setPage(page);
    result.setPerPage(perPage);
    return result;
  }

  public Account create(AccountCreate request) {
    Map<String, Object> user = new LinkedHashMap<>();
    user.put("username", required(request.getUsername(), "username"));
    user.put("email", required(request.getEmail(), "email"));
    user.put("firstName", required(request.getFirstName(), "firstName"));
    user.put("lastName", required(request.getLastName(), "lastName"));
    user.put("enabled", true);
    user.put("emailVerified", true);
    user.put("credentials", List.of(password(request.getPassword(), request.getTemporary())));
    String id = keycloak.create(user, "users");
    audit("account:create", id);
    return toAccount(keycloak.get(Map.of(), "users", id));
  }

  public Account update(UUID accountId, AccountUpdate request) {
    String id = accountId.toString();
    ObjectNode user = localAccount(id);
    boolean disabling = Boolean.FALSE.equals(request.getEnabled());
    if (disabling) {
      refuseOwnAccount(id);
    }
    // Keycloak drops the profile fields a PUT leaves out, so the whole record goes back.
    if (request.getEmail() != null) {
      user.put("email", required(request.getEmail(), "email"));
    }
    if (request.getFirstName() != null) {
      user.put("firstName", required(request.getFirstName(), "firstName"));
    }
    if (request.getLastName() != null) {
      user.put("lastName", required(request.getLastName(), "lastName"));
    }
    if (request.getEnabled() != null) {
      user.put("enabled", request.getEnabled().booleanValue());
    }
    keycloak.put(user, "users", id);
    cacheChanges.changed(CacheChanges.ACCOUNTS, id);
    if (disabling) {
      signOut(id);
    }
    audit(disabling ? "account:disable" : "account:update", id);
    return toAccount(keycloak.get(Map.of(), "users", id));
  }

  public void resetPassword(UUID accountId, AccountPassword request) {
    String id = accountId.toString();
    localAccount(id);
    keycloak.put(
        password(request.getPassword(), request.getTemporary()), "users", id, "reset-password");
    signOut(id);
    audit("account:password-reset", id);
  }

  public void delete(UUID accountId) {
    String id = accountId.toString();
    refuseOwnAccount(id);
    localAccount(id);
    keycloak.delete("users", id);
    cacheChanges.changed(CacheChanges.ACCOUNTS, id);
    transaction.executeWithoutResult(status -> removeRoles(id));
    authorizationService.evictCacheForUser(id);
    authorizationService.evictCacheForExternalId(id);
    audit("account:delete", id);
  }

  private void removeRoles(String externalId) {
    for (IdpUserEntity user : idpUsers.findByExternalId(externalId)) {
      for (RoleBindingSubjectType type :
          List.of(RoleBindingSubjectType.USER, RoleBindingSubjectType.SERVICE_ACCOUNT)) {
        List<RoleBindingEntity> bindings =
            roleBindings.findBySubjectTypeAndSubjectId(type, user.getId().toString());
        roleBindings.deleteAll(bindings);
        bindings.forEach(roleBindingAudit::deleted);
      }
    }
  }

  /** The account, if it is one the caller may change. */
  private ObjectNode localAccount(String id) {
    JsonNode user = keycloak.get(Map.of(), "users", id);
    if (!(user instanceof ObjectNode account)
        || OidcUserService.isServiceAccountUsername(account.path("username").asString(""))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such account");
    }
    if (!account.path("federationLink").asString("").isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "This account is managed in the directory");
    }
    requirePlatformAdminFor(id);
    return account;
  }

  /**
   * Setting a platform role holder's password is a way to become them, so only a platform
   * administrator may change such an account.
   */
  private void requirePlatformAdminFor(String targetId) {
    boolean targetHoldsSystemRole =
        roleBindingView.findByExternalId(targetId).stream()
                .anyMatch(b -> "SYSTEM".equalsIgnoreCase(b.getScopeType()))
            || holdsSystemRoleThroughGroup(targetId);
    if (!targetHoldsSystemRole) {
      return;
    }
    String caller = callerId();
    boolean callerIsAdmin =
        caller != null
            && roleBindingView.findByExternalId(caller).stream()
                .anyMatch(
                    b ->
                        "SYSTEM".equalsIgnoreCase(b.getScopeType())
                            && RoleRegistry.SYSTEM_ADMIN.equals(b.getRoleName()));
    if (!callerIsAdmin) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN,
          "Only a platform administrator can change the account of someone with a platform role");
    }
  }

  /** Covers a member who has not signed in yet, whom Muxon has no groups for. */
  private boolean holdsSystemRoleThroughGroup(String externalId) {
    List<String> systemGroups =
        roleBindings.findBySubjectType(RoleBindingSubjectType.GROUP).stream()
            .filter(b -> b.getScopeType() == com.yorel.muxon.api.enums.RoleScopeType.SYSTEM)
            .map(RoleBindingEntity::getSubjectId)
            .toList();
    if (systemGroups.isEmpty()) {
      return false;
    }
    for (JsonNode group : keycloak.get(Map.of("max", 1000), "users", externalId, "groups")) {
      if (systemGroups.contains(group.path("path").asString(""))) {
        return true;
      }
    }
    return false;
  }

  private void refuseOwnAccount(String id) {
    if (id.equals(callerId())) {
      throw new IllegalArgumentException("You cannot disable or delete your own account");
    }
  }

  /** Ends the sessions, so that the old password or a disabled account gets no new tokens. */
  private void signOut(String id) {
    keycloak.post(Map.of(), null, "users", id, "logout");
  }

  private static String callerId() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof UserPrincipal caller ? caller.id() : null;
  }

  private void audit(String action, String accountId) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("accountId", accountId);
    String caller = callerId();
    IdpUserEntity actor = null;
    if (caller != null) {
      details.put("actorExternalId", caller);
      actor = idpUsers.findByExternalId(caller).stream().findFirst().orElse(null);
    }
    auditService.logAction(action, actor, null, null, details);
  }

  private static Map<String, Object> password(String value, Boolean temporary) {
    return Map.of(
        "type",
        "password",
        "value",
        required(value, "password"),
        "temporary",
        temporary == null || temporary);
  }

  private static String required(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value;
  }

  private static Account toAccount(JsonNode user) {
    Account account = new Account();
    account.setId(user.path("id").asString());
    account.setUsername(user.path("username").asString());
    account.setEmail(user.path("email").asString(null));
    account.setFirstName(user.path("firstName").asString(null));
    account.setLastName(user.path("lastName").asString(null));
    account.setEnabled(user.path("enabled").asBoolean(false));
    account.setSource(
        user.path("federationLink").asString("").isEmpty()
            ? Account.SourceEnum.LOCAL
            : Account.SourceEnum.DIRECTORY);
    return account;
  }
}
