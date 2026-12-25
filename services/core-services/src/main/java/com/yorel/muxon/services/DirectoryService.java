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
import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.api.model.Directory;
import com.yorel.muxon.api.model.DirectoryGroup;
import com.yorel.muxon.api.model.DirectoryGroupList;
import com.yorel.muxon.api.model.DirectorySettings;
import com.yorel.muxon.api.model.DirectoryTestResult;
import com.yorel.muxon.api.model.GroupMapping;
import com.yorel.muxon.api.model.GroupMappingCreate;
import com.yorel.muxon.api.model.GroupMappingList;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.Constants;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.repository.IdpUserGroupRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/**
 * The connection to Active Directory or LDAP, kept in Keycloak as a user federation provider, and
 * the roles Muxon gives to directory groups. Muxon stores no copy of the connection or its
 * password.
 */
@Service
public class DirectoryService {

  private static final String PROVIDER_TYPE = "org.keycloak.storage.UserStorageProvider";
  private static final String MAPPER_TYPE = "org.keycloak.storage.ldap.mappers.LDAPStorageMapper";
  private static final String NAME = "muxon-directory";
  private static final String GROUP_MAPPER_NAME = "muxon-groups";

  /** What Keycloak shows instead of a stored password; sending it back keeps the password. */
  private static final String STORED_PASSWORD = "**********";

  private final KeycloakAdmin keycloak;
  private final RoleBindingRepository roleBindings;
  private final IdpUserGroupRepository userGroups;
  private final IdpUserRepository idpUsers;
  private final TenantRepository tenants;
  private final RoleRegistry roleRegistry;
  private final RoleBindingAudit roleBindingAudit;
  private final AuditService auditService;
  private final AuthorizationService authorizationService;
  private final GroupMembershipSync groupSync;
  private final TransactionTemplate transaction;
  private final RoleAssignmentPolicy roleAssignmentPolicy;

  public DirectoryService(
      KeycloakAdmin keycloak,
      RoleBindingRepository roleBindings,
      IdpUserGroupRepository userGroups,
      IdpUserRepository idpUsers,
      TenantRepository tenants,
      RoleRegistry roleRegistry,
      RoleBindingAudit roleBindingAudit,
      AuditService auditService,
      AuthorizationService authorizationService,
      GroupMembershipSync groupSync,
      TransactionTemplate transaction,
      RoleAssignmentPolicy roleAssignmentPolicy) {
    this.keycloak = keycloak;
    this.roleBindings = roleBindings;
    this.userGroups = userGroups;
    this.idpUsers = idpUsers;
    this.tenants = tenants;
    this.roleRegistry = roleRegistry;
    this.roleBindingAudit = roleBindingAudit;
    this.auditService = auditService;
    this.authorizationService = authorizationService;
    this.groupSync = groupSync;
    this.transaction = transaction;
    this.roleAssignmentPolicy = roleAssignmentPolicy;
  }

  public Directory get() {
    JsonNode provider = provider();
    Directory directory = new Directory();
    directory.setConfigured(provider != null);
    if (provider == null) {
      return directory;
    }
    JsonNode config = provider.path("config");
    directory.setType(
        "ad".equals(first(config, "vendor"))
            ? Directory.TypeEnum.ACTIVE_DIRECTORY
            : Directory.TypeEnum.LDAP);
    directory.setConnectionUrl(first(config, "connectionUrl"));
    directory.setStartTls(Boolean.parseBoolean(first(config, "startTls")));
    directory.setBindDn(first(config, "bindDn"));
    directory.setUsersDn(first(config, "usersDn"));
    directory.setUsernameAttribute(first(config, "usernameLDAPAttribute"));
    directory.setUserFilter(first(config, "customUserSearchFilter"));
    JsonNode mapper = groupMapper(provider.path("id").asString());
    if (mapper != null) {
      directory.setGroupsDn(first(mapper.path("config"), "groups.dn"));
    }
    return directory;
  }

  public Directory save(DirectorySettings settings) {
    check(settings);
    JsonNode existing = provider();
    String password = passwordFor(settings, existing);
    String realmId = keycloak.get(Map.of()).path("id").asString();
    Map<String, Object> provider = component(NAME, "ldap", PROVIDER_TYPE, realmId);
    provider.put("config", providerConfig(settings, password));
    String providerId;
    if (existing == null) {
      providerId = keycloak.create(provider, "components");
    } else {
      providerId = existing.path("id").asString();
      provider.put("id", providerId);
      keycloak.put(provider, "components", providerId);
    }
    mapGivenName(providerId);
    saveGroupMapper(providerId, settings);
    audit(existing == null ? "directory:create" : "directory:update", settings.getConnectionUrl());
    sync(providerId);
    return get();
  }

  public DirectoryTestResult test(DirectorySettings settings) {
    check(settings);
    JsonNode existing = provider();
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("connectionUrl", settings.getConnectionUrl().trim());
    request.put("bindDn", settings.getBindDn().trim());
    request.put("bindCredential", passwordFor(settings, existing));
    request.put("useTruststoreSpi", "always");
    request.put("connectionTimeout", "5000");
    request.put("startTls", String.valueOf(Boolean.TRUE.equals(settings.getStartTls())));
    request.put("authType", "simple");
    if (existing != null) {
      request.put("componentId", existing.path("id").asString());
    }
    DirectoryTestResult result = new DirectoryTestResult();
    for (String action : List.of("testConnection", "testAuthentication")) {
      request.put("action", action);
      try {
        keycloak.post(Map.of(), request, "testLDAPConnection");
      } catch (ResponseStatusException e) {
        if (e.getStatusCode() != HttpStatus.BAD_REQUEST) {
          throw e;
        }
        result.setSuccess(false);
        result.setMessage(
            action.equals("testConnection")
                ? "Could not connect to the directory server"
                : "Connected, but the directory refused the bind DN and password");
        return result;
      }
    }
    result.setSuccess(true);
    result.setMessage("Connected and signed in to the directory");
    return result;
  }

  public void sync() {
    sync(requireProvider().path("id").asString());
  }

  public void delete() {
    JsonNode provider = requireProvider();
    keycloak.delete("components", provider.path("id").asString());
    transaction.executeWithoutResult(
        status -> {
          List<RoleBindingEntity> mappings =
              roleBindings.findBySubjectType(RoleBindingSubjectType.GROUP);
          roleBindings.deleteAll(mappings);
          mappings.forEach(roleBindingAudit::deleted);
          userGroups.deleteAll();
        });
    rolesChanged();
    audit("directory:delete", first(provider.path("config"), "connectionUrl"));
  }

  public DirectoryGroupList groups(String query) {
    requireProvider();
    Map<String, Object> search = new LinkedHashMap<>();
    if (query != null && !query.isBlank()) {
      search.put("search", query.trim());
    }
    search.put("max", 100);
    List<DirectoryGroup> items = new ArrayList<>();
    for (JsonNode group : keycloak.get(search, "groups")) {
      DirectoryGroup item = new DirectoryGroup();
      item.setName(group.path("name").asString());
      item.setPath(group.path("path").asString());
      items.add(item);
    }
    DirectoryGroupList result = new DirectoryGroupList();
    result.setItems(items);
    return result;
  }

  public GroupMappingList mappings() {
    GroupMappingList result = new GroupMappingList();
    result.setItems(
        roleBindings.findBySubjectType(RoleBindingSubjectType.GROUP).stream()
            .map(this::toMapping)
            .sorted(
                java.util.Comparator.comparing(GroupMapping::getGroup)
                    .thenComparing(GroupMapping::getRoleName))
            .toList());
    return result;
  }

  public GroupMapping createMapping(GroupMappingCreate request) {
    requireProvider();
    String group = groupPath(request.getGroup());
    boolean system = request.getScopeType() == GroupMappingCreate.ScopeTypeEnum.SYSTEM;
    RoleRegistry.Role role = roleRegistry.getRoleByName(request.getRoleName());
    if (role == null || system != "system".equals(role.scopeType())) {
      throw new IllegalArgumentException("Choose a " + (system ? "platform" : "tenant") + " role");
    }
    UUID scopeId = system ? UUID.fromString(Constants.SYSTEM_ID) : request.getTenantId();
    if (!system) {
      if (scopeId == null || !tenants.existsById(scopeId)) {
        throw new IllegalArgumentException("Choose an existing tenant");
      }
      refuseOwnPermanentTenantRole(group);
    }
    RoleScopeType scopeType = system ? RoleScopeType.SYSTEM : RoleScopeType.TENANT;
    // A custom role that manages users must not give a group more than its holder has.
    roleAssignmentPolicy.requireAssignable(role.name(), scopeType, scopeId);
    RoleBindingEntity binding =
        transaction.execute(
            status -> {
              boolean exists =
                  roleBindings
                      .findBySubjectTypeAndSubjectId(RoleBindingSubjectType.GROUP, group)
                      .stream()
                      .anyMatch(
                          b ->
                              b.getRoleName().equals(role.name())
                                  && b.getScopeType() == scopeType
                                  && Objects.equals(b.getScopeId(), scopeId));
              if (exists) {
                throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "The group already has this role");
              }
              RoleBindingEntity entity = new RoleBindingEntity();
              entity.setId(UUID.randomUUID());
              entity.setRoleName(role.name());
              entity.setSubjectType(RoleBindingSubjectType.GROUP);
              entity.setSubjectId(group);
              entity.setScopeType(scopeType);
              entity.setScopeId(scopeId);
              entity.setCreatedBy(callerRecord() == null ? null : callerRecord().getId());
              entity.setCreatedAt(Instant.now());
              RoleBindingEntity saved = roleBindings.save(entity);
              roleBindingAudit.created(saved);
              return saved;
            });
    rolesChanged();
    return toMapping(binding);
  }

  public void deleteMapping(UUID mappingId) {
    transaction.executeWithoutResult(
        status -> {
          RoleBindingEntity binding =
              roleBindings
                  .findById(mappingId)
                  .filter(b -> b.getSubjectType() == RoleBindingSubjectType.GROUP)
                  .orElseThrow(
                      () ->
                          new ResponseStatusException(
                              HttpStatus.NOT_FOUND, "No such group mapping"));
          roleBindings.delete(binding);
          roleBindingAudit.deleted(binding);
        });
    rolesChanged();
  }

  private void rolesChanged() {
    groupSync.forgetAll();
    authorizationService.evictAllUserPermissions();
    idpUsers.findAll().stream()
        .map(IdpUserEntity::getExternalId)
        .forEach(authorizationService::evictCacheForExternalId);
  }

  /**
   * An edition that makes administrators' own tenant roles temporary must not be bypassed by giving
   * a tenant role, which has no end, to a group the caller is in.
   */
  private void refuseOwnPermanentTenantRole(String group) {
    String caller = callerId();
    if (caller == null || !authorizationService.ownTenantRolesMustExpire(caller)) {
      return;
    }
    for (JsonNode own : keycloak.get(Map.of("max", 1000), "users", caller, "groups")) {
      if (group.equals(own.path("path").asString())) {
        throw new IllegalArgumentException(
            "You are in this group. A system administrator needs an expiry date on their own tenant"
                + " role, so ask another administrator or take temporary access instead.");
      }
    }
  }

  private String groupPath(String group) {
    String path = group == null ? "" : group.trim();
    if (!path.startsWith("/") || path.length() < 2) {
      throw new IllegalArgumentException("Choose a directory group");
    }
    List<String> segments = new ArrayList<>(List.of("group-by-path"));
    segments.addAll(List.of(path.substring(1).split("/")));
    try {
      return keycloak.get(Map.of(), segments.toArray(String[]::new)).path("path").asString();
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new IllegalArgumentException("No such group: " + path);
      }
      throw e;
    }
  }

  private GroupMapping toMapping(RoleBindingEntity binding) {
    GroupMapping mapping = new GroupMapping();
    mapping.setId(binding.getId());
    mapping.setGroup(binding.getSubjectId());
    mapping.setRoleName(binding.getRoleName());
    if (binding.getScopeType() == RoleScopeType.TENANT) {
      mapping.setScopeType(GroupMapping.ScopeTypeEnum.TENANT);
      mapping.setTenantId(binding.getScopeId());
      tenants
          .findById(binding.getScopeId())
          .map(TenantEntity::getName)
          .ifPresent(mapping::setTenantName);
    } else {
      mapping.setScopeType(GroupMapping.ScopeTypeEnum.SYSTEM);
    }
    return mapping;
  }

  private JsonNode provider() {
    for (JsonNode component : keycloak.get(Map.of("type", PROVIDER_TYPE), "components")) {
      if ("ldap".equals(component.path("providerId").asString())) {
        return component;
      }
    }
    return null;
  }

  private JsonNode requireProvider() {
    JsonNode provider = provider();
    if (provider == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No directory is connected");
    }
    return provider;
  }

  private JsonNode groupMapper(String providerId) {
    for (JsonNode mapper :
        keycloak.get(Map.of("parent", providerId, "type", MAPPER_TYPE), "components")) {
      if (GROUP_MAPPER_NAME.equals(mapper.path("name").asString())) {
        return mapper;
      }
    }
    return null;
  }

  /**
   * For most directories Keycloak reads the first name from {@code cn}, which is the full name, so
   * the surname would be shown twice.
   */
  private void mapGivenName(String providerId) {
    for (JsonNode mapper :
        keycloak.get(Map.of("parent", providerId, "type", MAPPER_TYPE), "components")) {
      if (!"first name".equals(mapper.path("name").asString())) {
        continue;
      }
      Map<String, Object> config = new LinkedHashMap<>();
      for (Map.Entry<String, JsonNode> setting : mapper.path("config").properties()) {
        put(config, setting.getKey(), setting.getValue().path(0).asString());
      }
      put(config, "ldap.attribute", "givenName");
      String id = mapper.path("id").asString();
      Map<String, Object> updated =
          component("first name", mapper.path("providerId").asString(), MAPPER_TYPE, providerId);
      updated.put("id", id);
      updated.put("config", config);
      keycloak.put(updated, "components", id);
    }
  }

  private void saveGroupMapper(String providerId, DirectorySettings settings) {
    JsonNode existing = groupMapper(providerId);
    if (isBlank(settings.getGroupsDn())) {
      if (existing != null) {
        keycloak.delete("components", existing.path("id").asString());
      }
      return;
    }
    boolean activeDirectory = activeDirectory(settings);
    Map<String, Object> config = new LinkedHashMap<>();
    put(config, "groups.dn", settings.getGroupsDn().trim());
    put(config, "group.name.ldap.attribute", "cn");
    put(config, "group.object.classes", activeDirectory ? "group" : "groupOfNames");
    put(config, "membership.ldap.attribute", "member");
    put(config, "membership.attribute.type", "DN");
    put(config, "membership.user.ldap.attribute", usernameAttribute(settings));
    put(config, "memberof.ldap.attribute", "memberOf");
    put(config, "mode", "READ_ONLY");
    put(config, "user.roles.retrieve.strategy", "LOAD_GROUPS_BY_MEMBER_ATTRIBUTE");
    put(config, "preserve.group.inheritance", "false");
    put(config, "drop.non.existing.groups.during.sync", "false");
    Map<String, Object> mapper =
        component(GROUP_MAPPER_NAME, "group-ldap-mapper", MAPPER_TYPE, providerId);
    mapper.put("config", config);
    if (existing == null) {
      keycloak.create(mapper, "components");
    } else {
      String id = existing.path("id").asString();
      mapper.put("id", id);
      keycloak.put(mapper, "components", id);
    }
  }

  private void sync(String providerId) {
    keycloak.post(Map.of("action", "triggerFullSync"), null, "user-storage", providerId, "sync");
    JsonNode mapper = groupMapper(providerId);
    if (mapper != null) {
      keycloak.post(
          Map.of("direction", "fedToKeycloak"),
          null,
          "user-storage",
          providerId,
          "mappers",
          mapper.path("id").asString(),
          "sync");
    }
  }

  private static Map<String, Object> component(
      String name, String providerId, String providerType, String parentId) {
    Map<String, Object> component = new LinkedHashMap<>();
    component.put("name", name);
    component.put("providerId", providerId);
    component.put("providerType", providerType);
    component.put("parentId", parentId);
    return component;
  }

  private Map<String, Object> providerConfig(DirectorySettings settings, String password) {
    boolean activeDirectory = activeDirectory(settings);
    String username = usernameAttribute(settings);
    Map<String, Object> config = new LinkedHashMap<>();
    put(config, "enabled", "true");
    put(config, "vendor", activeDirectory ? "ad" : "other");
    put(config, "connectionUrl", settings.getConnectionUrl().trim());
    put(config, "startTls", String.valueOf(Boolean.TRUE.equals(settings.getStartTls())));
    put(config, "useTruststoreSpi", "always");
    put(config, "authType", "simple");
    put(config, "bindDn", settings.getBindDn().trim());
    put(config, "bindCredential", password);
    put(config, "usersDn", settings.getUsersDn().trim());
    put(config, "usernameLDAPAttribute", username);
    put(config, "rdnLDAPAttribute", activeDirectory ? "cn" : username);
    put(config, "uuidLDAPAttribute", activeDirectory ? "objectGUID" : "entryUUID");
    put(
        config,
        "userObjectClasses",
        activeDirectory
            ? "person, organizationalPerson, user"
            : "inetOrgPerson, organizationalPerson");
    if (!isBlank(settings.getUserFilter())) {
      put(config, "customUserSearchFilter", settings.getUserFilter().trim());
    }
    put(config, "searchScope", "2");
    put(config, "editMode", "READ_ONLY");
    put(config, "importEnabled", "true");
    // A cached user keeps the groups they had; reading them again is how access is taken away.
    put(config, "cachePolicy", "NO_CACHE");
    put(config, "syncRegistrations", "false");
    put(config, "trustEmail", "true");
    put(config, "pagination", "true");
    // Picks up accounts that were disabled or removed in the directory.
    put(config, "changedSyncPeriod", "900");
    put(config, "fullSyncPeriod", "86400");
    return config;
  }

  private static void check(DirectorySettings settings) {
    if (settings.getType() == null
        || isBlank(settings.getConnectionUrl())
        || isBlank(settings.getBindDn())
        || isBlank(settings.getUsersDn())) {
      throw new IllegalArgumentException("type, connectionUrl, bindDn and usersDn are required");
    }
    String url = settings.getConnectionUrl().trim().toLowerCase(java.util.Locale.ROOT);
    if (!url.startsWith("ldap://") && !url.startsWith("ldaps://")) {
      throw new IllegalArgumentException("The address must start with ldap:// or ldaps://");
    }
    String filter = settings.getUserFilter();
    if (!isBlank(filter) && !(filter.trim().startsWith("(") && filter.trim().endsWith(")"))) {
      throw new IllegalArgumentException("The user filter must be in parentheses");
    }
  }

  private static String passwordFor(DirectorySettings settings, JsonNode existing) {
    if (!isBlank(settings.getBindPassword())) {
      return settings.getBindPassword();
    }
    // A stored password is only ever sent to the server it was entered for.
    if (existing != null
        && settings
            .getConnectionUrl()
            .trim()
            .equals(first(existing.path("config"), "connectionUrl"))) {
      return STORED_PASSWORD;
    }
    throw new IllegalArgumentException("Enter the bind password");
  }

  private static boolean activeDirectory(DirectorySettings settings) {
    return settings.getType() == DirectorySettings.TypeEnum.ACTIVE_DIRECTORY;
  }

  private static String usernameAttribute(DirectorySettings settings) {
    if (!isBlank(settings.getUsernameAttribute())) {
      return settings.getUsernameAttribute().trim();
    }
    return activeDirectory(settings) ? "sAMAccountName" : "uid";
  }

  /** Keycloak keeps every component setting as a list of strings. */
  private static void put(Map<String, Object> config, String name, String value) {
    config.put(name, List.of(value));
  }

  private static String first(JsonNode config, String name) {
    return config.path(name).path(0).asString(null);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static String callerId() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof UserPrincipal caller ? caller.id() : null;
  }

  private IdpUserEntity callerRecord() {
    String caller = callerId();
    return caller == null
        ? null
        : idpUsers.findByExternalId(caller).stream().findFirst().orElse(null);
  }

  private void audit(String action, String connectionUrl) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("connectionUrl", connectionUrl);
    String caller = callerId();
    if (caller != null) {
      details.put("actorExternalId", caller);
    }
    auditService.logAction(action, callerRecord(), null, null, details);
  }
}
