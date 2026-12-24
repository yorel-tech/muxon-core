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

import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.UuidUtils;
import com.yorel.muxon.db.model.AuditLogEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.repository.AuditLogRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Who has temporary access to a tenant, and how the roles in it changed. */
@Service
public class TenantAccessService {

  private static final String ROLE_BINDING_ACTIONS = "role_binding:";

  private final UserRoleBindingViewRepository roleBindings;
  private final AuditLogRepository auditLogs;
  private final IdpUserRepository idpUsers;
  private final RoleRegistry roleRegistry;
  private final AuthorizationService authorizationService;
  private final ObjectMapper objectMapper;

  public TenantAccessService(
      UserRoleBindingViewRepository roleBindings,
      AuditLogRepository auditLogs,
      IdpUserRepository idpUsers,
      RoleRegistry roleRegistry,
      AuthorizationService authorizationService,
      ObjectMapper objectMapper) {
    this.roleBindings = roleBindings;
    this.auditLogs = auditLogs;
    this.idpUsers = idpUsers;
    this.roleRegistry = roleRegistry;
    this.authorizationService = authorizationService;
    this.objectMapper = objectMapper;
  }

  /**
   * A role that ends by itself.
   *
   * @param secondsLeft lets a client count down without relying on its own clock; rounded up, so
   *     that the role has ended here when the client reaches zero
   * @param canExtend whether the holder may give themselves more time
   */
  public record TemporaryRole(
      String roleName,
      String roleDescription,
      Instant expiresAt,
      long secondsLeft,
      boolean canExtend) {}

  /**
   * One change to a role in the tenant.
   *
   * @param change create, update or delete
   * @param actorName null when the user has been deleted
   */
  public record RoleChange(
      UUID id,
      String change,
      Instant changedAt,
      String actorName,
      String subjectName,
      boolean ownRole,
      String roleDescription,
      String previousRoleDescription,
      Instant expiresAt,
      Instant previousExpiresAt) {}

  /** The caller's roles in this tenant that have an end, the first to end first. */
  public List<TemporaryRole> temporaryRolesOf(UserPrincipal caller, UUID tenantId) {
    Instant now = Instant.now();
    boolean canExtend =
        authorizationService.ownTenantRolesMustExpire(caller.id())
            && authorizationService.isAllowedForTenant(
                caller, Permission.Actions.USER_MANAGE, tenantId.toString());
    return roleBindings.findByExternalId(caller.id()).stream()
        .filter(b -> "TENANT".equals(b.getScopeType()) && tenantId.equals(b.getScopeId()))
        .filter(b -> b.getExpiresAt() != null && b.getExpiresAt().isAfter(now))
        .sorted(Comparator.comparing(b -> b.getExpiresAt()))
        .map(
            b ->
                new TemporaryRole(
                    b.getRoleName(),
                    describe(b.getRoleName()),
                    b.getExpiresAt(),
                    Duration.between(now, b.getExpiresAt()).toSeconds() + 1,
                    canExtend))
        .toList();
  }

  /** The latest changes to roles in this tenant, newest first. */
  @Transactional(readOnly = true)
  public List<RoleChange> roleChanges(UUID tenantId, int limit) {
    List<AuditLogEntity> entries =
        auditLogs.findByTenant_IdAndActionStartingWithOrderByCreatedAtDesc(
            tenantId, ROLE_BINDING_ACTIONS, Limit.of(limit));
    Map<UUID, JsonNode> details =
        entries.stream().collect(Collectors.toMap(AuditLogEntity::getId, this::detailsOf));
    Map<String, String> names =
        idpUsers
            .findAllById(
                details.values().stream()
                    .map(d -> text(d, "subjectId"))
                    .filter(Objects::nonNull)
                    .filter(UuidUtils::isValidUUID)
                    .map(UUID::fromString)
                    .distinct()
                    .toList())
            .stream()
            .collect(Collectors.toMap(u -> u.getId().toString(), nameOf()));
    return entries.stream().map(e -> toRoleChange(e, details.get(e.getId()), names)).toList();
  }

  private RoleChange toRoleChange(
      AuditLogEntity entry, JsonNode details, Map<String, String> names) {
    IdpUserEntity actor = entry.getActorUser();
    String subjectId = text(details, "subjectId");
    String previousRole = text(details, "previousRoleName");
    return new RoleChange(
        entry.getId(),
        entry.getAction().substring(ROLE_BINDING_ACTIONS.length()),
        entry.getCreatedAt(),
        actor == null ? null : nameOf().apply(actor),
        subjectId == null ? null : names.getOrDefault(subjectId, subjectId),
        actor != null && actor.getId().toString().equals(subjectId),
        describe(text(details, "roleName")),
        previousRole == null ? null : describe(previousRole),
        instant(details, "expiresAt"),
        instant(details, "previousExpiresAt"));
  }

  private JsonNode detailsOf(AuditLogEntity entry) {
    return entry.getPayload() == null
        ? objectMapper.createObjectNode()
        : objectMapper.readTree(entry.getPayload()).path("data");
  }

  private String describe(String roleName) {
    RoleRegistry.Role role = roleName == null ? null : roleRegistry.getRoleByName(roleName);
    return role == null ? roleName : role.description();
  }

  private static Function<IdpUserEntity, String> nameOf() {
    return user ->
        user.getDisplayName() != null && !user.getDisplayName().isBlank()
            ? user.getDisplayName()
            : Objects.requireNonNullElse(user.getUsername(), user.getId().toString());
  }

  private static String text(JsonNode details, String field) {
    JsonNode value = details.path(field);
    return value.isMissingNode() || value.isNull() ? null : value.asString();
  }

  private static Instant instant(JsonNode details, String field) {
    String value = text(details, field);
    return value == null ? null : Instant.parse(value);
  }
}
