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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.yorel.muxon.api.enums.RoleBindingSubjectType;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.IdentityProviderEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.IdpUserGroupEntity;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import com.yorel.muxon.db.repository.IdpUserGroupRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/**
 * Keeps the stored groups of a signed-in user up to date, so that roles given to groups apply.
 * Muxon asks the identity provider at the first request of each new token and then at most once per
 * cache lifetime, and only while some group has a role.
 */
@Component
public class GroupMembershipSync {

  private static final Logger log = LoggerFactory.getLogger(GroupMembershipSync.class);

  private final KeycloakAdmin keycloak;
  private final RoleBindingRepository roleBindings;
  private final IdpUserRepository idpUsers;
  private final IdpUserGroupRepository userGroups;
  private final IdentityProviderRepository identityProviders;
  private final AuthorizationService authorizationService;
  private final TransactionTemplate transaction;
  private final CacheChanges cacheChanges;

  /** External user ID to the issue time of the newest token whose user was looked up. */
  private final Cache<String, Instant> synced;

  public GroupMembershipSync(
      KeycloakAdmin keycloak,
      RoleBindingRepository roleBindings,
      IdpUserRepository idpUsers,
      IdpUserGroupRepository userGroups,
      IdentityProviderRepository identityProviders,
      AuthorizationService authorizationService,
      TransactionTemplate transaction,
      CacheChanges cacheChanges,
      @Value("${authz.cache.ttl-seconds:300}") long ttlSeconds) {
    this.keycloak = keycloak;
    this.roleBindings = roleBindings;
    this.idpUsers = idpUsers;
    this.userGroups = userGroups;
    this.identityProviders = identityProviders;
    this.authorizationService = authorizationService;
    this.transaction = transaction;
    this.cacheChanges = cacheChanges;
    this.synced =
        Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterWrite(Duration.ofSeconds(ttlSeconds))
            .build();
    cacheChanges.onChange(CacheChanges.GROUPS, key -> synced.invalidateAll());
  }

  /** Call before reading the roles of the token's user. */
  public void sync(Jwt jwt) {
    String externalId = jwt.getSubject();
    Instant issuedAt = jwt.getIssuedAt() == null ? Instant.EPOCH : jwt.getIssuedAt();
    Instant last = synced.getIfPresent(externalId);
    if (last != null && !issuedAt.isAfter(last)) {
      return;
    }
    String username = jwt.getClaimAsString("preferred_username");
    if (OidcUserService.isServiceAccountUsername(username)) {
      return;
    }
    try {
      if (roleBindings.existsBySubjectType(RoleBindingSubjectType.GROUP)) {
        store(externalId, jwt, groupsOf(externalId));
      }
      synced.put(externalId, issuedAt);
    } catch (RuntimeException e) {
      // The stored groups stay in use; the next request tries again.
      log.warn("Could not read the groups of user {}: {}", externalId, e.getMessage());
    }
  }

  /**
   * The same for a request that carries no token of the identity provider, such as one with an API
   * token, so that such a request does not keep a group's role after its owner left the group.
   */
  public void refresh(String externalId) {
    if (synced.getIfPresent(externalId) != null) {
      return;
    }
    try {
      if (roleBindings.existsBySubjectType(RoleBindingSubjectType.GROUP)) {
        store(externalId, null, groupsOf(externalId));
      }
      // Any token of the identity provider is newer than this, and is looked up again.
      synced.put(externalId, Instant.EPOCH);
    } catch (RuntimeException e) {
      log.warn("Could not read the groups of user {}: {}", externalId, e.getMessage());
    }
  }

  /** Call when the groups that have roles change, so that everyone is looked up again. */
  public void forgetAll() {
    cacheChanges.changedAll(CacheChanges.GROUPS);
  }

  private Set<String> groupsOf(String externalId) {
    Set<String> paths = new HashSet<>();
    try {
      for (JsonNode group :
          keycloak.get(java.util.Map.of("max", 1000), "users", externalId, "groups")) {
        paths.add(group.path("path").asString());
      }
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() != HttpStatus.NOT_FOUND) {
        throw e;
      }
    }
    return paths;
  }

  private void store(String externalId, Jwt jwt, Set<String> groups) {
    Set<String> mapped =
        roleBindings.findBySubjectType(RoleBindingSubjectType.GROUP).stream()
            .map(b -> b.getSubjectId())
            .collect(Collectors.toSet());
    Boolean changed =
        transaction.execute(
            status -> {
              IdpUserEntity user =
                  idpUsers.findByExternalId(externalId).stream().findFirst().orElse(null);
              if (user == null) {
                // Only people a group gives something to get a record.
                if (jwt == null || groups.stream().noneMatch(mapped::contains)) {
                  return false;
                }
                user = newUser(jwt);
              }
              UUID userId = user.getId();
              List<IdpUserGroupEntity> stored = userGroups.findByIdpUserId(userId);
              Set<String> before =
                  stored.stream().map(IdpUserGroupEntity::getGroupName).collect(Collectors.toSet());
              if (before.equals(groups)) {
                return false;
              }
              userGroups.deleteAll(
                  stored.stream().filter(g -> !groups.contains(g.getGroupName())).toList());
              userGroups.saveAll(
                  groups.stream()
                      .filter(g -> !before.contains(g))
                      .map(g -> new IdpUserGroupEntity(userId, g))
                      .toList());
              return true;
            });
    if (Boolean.TRUE.equals(changed)) {
      authorizationService.evictCacheForUser(externalId);
      authorizationService.evictCacheForExternalId(externalId);
    }
  }

  private IdpUserEntity newUser(Jwt jwt) {
    IdentityProviderEntity idp =
        identityProviders.findSystemProvider().stream()
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("No system identity provider"));
    IdpUserEntity user = new IdpUserEntity();
    user.setId(UUID.randomUUID());
    user.setIdentityProviderId(idp.getId());
    user.setExternalId(jwt.getSubject());
    user.setUsername(jwt.getClaimAsString("preferred_username"));
    user.setEmail(jwt.getClaimAsString("email"));
    user.setDisplayName(jwt.getClaimAsString("name"));
    user.setCreatedAt(Instant.now());
    user.setUpdatedAt(Instant.now());
    return idpUsers.save(user);
  }
}
