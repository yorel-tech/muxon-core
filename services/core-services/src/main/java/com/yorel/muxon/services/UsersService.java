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
import com.yorel.muxon.api.model.OidcUser;
import com.yorel.muxon.api.model.OidcUserList;
import com.yorel.muxon.api.model.RoleBinding;
import com.yorel.muxon.api.model.RoleBindingBulkCreate;
import com.yorel.muxon.api.model.RoleBindingCreateItem;
import com.yorel.muxon.api.model.RoleBindingList;
import com.yorel.muxon.api.model.RoleUpdateRequest;
import com.yorel.muxon.api.model.User;
import com.yorel.muxon.api.model.UserList;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.Constants;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.common.UuidUtils;
import com.yorel.muxon.db.model.IdentityProviderEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.OidcMetadata;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.RoleBindingRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.services.model.OidcUserInfo;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Service for user management operations. Handles listing, adding, updating, and deleting users for
 * system and tenant scopes.
 */
@Service
public class UsersService {

  /** Subjects that sign in with a token. Their bindings point at an idp_users row. */
  private static final Set<RoleBindingSubjectType> SIGN_IN_SUBJECTS =
      Set.of(RoleBindingSubjectType.USER, RoleBindingSubjectType.SERVICE_ACCOUNT);

  @Autowired private UserRoleBindingViewRepository userRoleBindingViewRepository;

  @Autowired private IdpUserRepository idpUserRepository;

  @Autowired private IdentityProviderRepository identityProviderRepository;

  @Autowired private RoleBindingRepository roleBindingRepository;

  @Autowired private AuthorizationService authorizationService;

  @Autowired private OidcUserService oidcUserService;

  @Autowired private RoleBindingAudit roleBindingAudit;

  @Autowired private RoleAssignmentPolicy roleAssignmentPolicy;

  /** List system users. Returns users who have system-level role bindings. */
  public UserList listSystemUsers(Integer page, Integer perPage, String query) {
    Pageable pageable = PageRequest.of(page - 1, perPage, Sort.by("username").ascending());

    Page<UserRoleBindingViewEntity> resultPage;
    if (query != null && !query.isEmpty()) {
      // Search by username or email
      String searchPattern = "%" + query.toLowerCase() + "%";
      resultPage =
          userRoleBindingViewRepository.findByScopeTypeAndScopeIdAndUsernameOrEmail(
              "SYSTEM", UUID.fromString(Constants.SYSTEM_ID), searchPattern, pageable);
    } else {
      resultPage =
          userRoleBindingViewRepository.findByScopeTypeAndScopeId(
              "SYSTEM", UUID.fromString(Constants.SYSTEM_ID), pageable);
    }

    UserList response = new UserList();
    response.setItems(
        resultPage.getContent().stream()
            .map(this::mapViewEntityToApi)
            .collect(Collectors.toList()));
    response.setTotal((int) resultPage.getTotalElements());
    response.setPage(page);
    response.setPerPage(perPage);
    return response;
  }

  /**
   * List tenant users. Returns users who have tenant-level role bindings for the specified tenant.
   */
  public UserList listTenantUsers(UUID tenantId, Integer page, Integer perPage, String query) {
    Pageable pageable = PageRequest.of(page - 1, perPage, Sort.by("username").ascending());

    Page<UserRoleBindingViewEntity> resultPage;
    if (query != null && !query.isEmpty()) {
      // Search by username or email within tenant
      String searchPattern = "%" + query.toLowerCase() + "%";
      resultPage =
          userRoleBindingViewRepository.findByScopeTypeAndScopeIdAndUsernameOrEmail(
              "TENANT", tenantId, searchPattern, pageable);
    } else {
      resultPage =
          userRoleBindingViewRepository.findByScopeTypeAndScopeId("TENANT", tenantId, pageable);
    }

    UserList response = new UserList();
    response.setItems(
        resultPage.getContent().stream()
            .map(this::mapViewEntityToApi)
            .collect(Collectors.toList()));
    response.setTotal((int) resultPage.getTotalElements());
    response.setPage(page);
    response.setPerPage(perPage);
    return response;
  }

  /**
   * List IDP users from Keycloak. This is a discovery endpoint - users are NOT stored in the
   * database yet.
   */
  public OidcUserList listIdpUsers(UUID idpId, Integer page, Integer perPage, String query) {
    IdentityProviderEntity idp =
        identityProviderRepository
            .findById(idpId)
            .orElseThrow(() -> new RuntimeException("Identity provider not found: " + idpId));

    if (!(idp instanceof OidcIdentityProviderEntity)) {
      throw new RuntimeException("Identity provider is not an OIDC provider: " + idpId);
    }

    OidcIdentityProviderEntity oidcIdp = (OidcIdentityProviderEntity) idp;
    OidcMetadata oidcMetadata = oidcIdp.getOidcMetadata();
    if (oidcMetadata == null
        || oidcMetadata.getClientId() == null
        || oidcMetadata.getClientSecret() == null) {
      throw new RuntimeException("Identity provider credentials not configured for user lookup");
    }

    // Decrypt client secret before using it
    String decryptedClientSecret = EncryptionUtil.decrypt(oidcMetadata.getClientSecret());

    List<OidcUserInfo> oidcUsers =
        oidcUserService.getUsers(
            oidcMetadata.resolveServerIssuerUri(),
            oidcMetadata.getClientId(),
            decryptedClientSecret);

    // Filter by query if provided
    List<OidcUserInfo> filteredUsers;
    if (query != null && !query.isEmpty()) {
      String searchPattern = query.toLowerCase();
      filteredUsers =
          oidcUsers.stream()
              .filter(
                  u ->
                      (u.getPreferredUsername() != null
                              && u.getPreferredUsername().toLowerCase().contains(searchPattern))
                          || (u.getEmail() != null
                              && u.getEmail().toLowerCase().contains(searchPattern)))
              .collect(Collectors.toList());
    } else {
      filteredUsers = oidcUsers;
    }

    // Pagination
    int fromIndex = (page - 1) * perPage;
    int toIndex = Math.min(fromIndex + perPage, filteredUsers.size());
    List<OidcUserInfo> paginatedUsers = filteredUsers.subList(fromIndex, toIndex);

    OidcUserList response = new OidcUserList();
    response.setItems(
        paginatedUsers.stream().map(this::mapOidcUserToApi).collect(Collectors.toList()));
    response.setTotal(filteredUsers.size());
    response.setPage(page);
    response.setPerPage(perPage);
    return response;
  }

  /** Add users to system. Creates idp_user entries (if needed) and system-level role bindings. */
  @Transactional
  public RoleBindingList addSystemUsers(RoleBindingBulkCreate request) {
    // Ensure all bindings have SYSTEM scope
    for (var binding : request.getBindings()) {
      if (!RoleBindingCreateItem.ScopeTypeEnum.SYSTEM.equals(binding.getScopeType())) {
        throw new RuntimeException("System user addition requires SYSTEM scope type");
      }
      if (binding.getScopeId() != null) {
        throw new RuntimeException("System scope must have null scope_id");
      }
    }

    return persistBulkRoleBindings(request);
  }

  /** Add users to tenant. Creates idp_user entries (if needed) and tenant-level role bindings. */
  @Transactional
  public RoleBindingList addTenantUsers(UUID tenantId, RoleBindingBulkCreate request) {
    // Ensure all bindings have TENANT scope with correct tenantId
    for (var binding : request.getBindings()) {
      if (!RoleBindingCreateItem.ScopeTypeEnum.TENANT.equals(binding.getScopeType())) {
        throw new RuntimeException("Tenant user addition requires TENANT scope type");
      }
      if (!tenantId.equals(binding.getScopeId())) {
        throw new RuntimeException("Tenant scope must match tenantId parameter");
      }
    }

    return persistBulkRoleBindings(request);
  }

  /** Delete system user. Removes user from system by deleting their system-level role bindings. */
  @Transactional
  public void deleteSystemUser(UUID userId) {
    List<RoleBindingEntity> bindings =
        roleBindingRepository.findBySubjectTypeInAndSubjectId(SIGN_IN_SUBJECTS, userId.toString());

    // Filter for SYSTEM scope only
    List<RoleBindingEntity> systemBindings =
        bindings.stream()
            .filter(b -> RoleScopeType.SYSTEM.equals(b.getScopeType()))
            .collect(Collectors.toList());

    if (systemBindings.isEmpty()) {
      throw new RuntimeException("No system role bindings found for user: " + userId);
    }

    roleBindingRepository.deleteAll(systemBindings);
    systemBindings.forEach(roleBindingAudit::deleted);
    evictCachesForUser(userId);
  }

  /** Delete tenant user. Removes user from tenant by deleting their tenant-level role bindings. */
  @Transactional
  public void deleteTenantUser(UUID tenantId, UUID userId) {
    List<RoleBindingEntity> bindings =
        roleBindingRepository.findBySubjectTypeInAndSubjectId(SIGN_IN_SUBJECTS, userId.toString());

    // Filter for TENANT scope with matching tenantId
    List<RoleBindingEntity> tenantBindings =
        bindings.stream()
            .filter(
                b ->
                    RoleScopeType.TENANT.equals(b.getScopeType())
                        && tenantId.equals(b.getScopeId()))
            .collect(Collectors.toList());

    if (tenantBindings.isEmpty()) {
      throw new RuntimeException(
          "No tenant role bindings found for user: " + userId + " in tenant: " + tenantId);
    }

    roleBindingRepository.deleteAll(tenantBindings);
    tenantBindings.forEach(roleBindingAudit::deleted);
    evictCachesForUser(userId);
  }

  /** Update system user role. Updates user's role within the system. */
  @Transactional
  public RoleBinding updateSystemUserRole(UUID userId, RoleUpdateRequest request) {
    List<RoleBindingEntity> bindings =
        roleBindingRepository.findBySubjectTypeInAndSubjectId(SIGN_IN_SUBJECTS, userId.toString());

    // Find SYSTEM scope binding
    RoleBindingEntity systemBinding =
        bindings.stream()
            .filter(b -> RoleScopeType.SYSTEM.equals(b.getScopeType()))
            .findFirst()
            .orElseThrow(
                () -> new RuntimeException("No system role binding found for user: " + userId));

    roleAssignmentPolicy.requireAssignable(
        request.getRoleName(), RoleScopeType.SYSTEM, systemBinding.getScopeId());

    String previousRole = systemBinding.getRoleName();
    Instant previousExpiry = systemBinding.getExpiresAt();
    systemBinding.setRoleName(request.getRoleName());
    if (request.getExpiresAt() != null) {
      systemBinding.setExpiresAt(request.getExpiresAt().toInstant());
    } else {
      systemBinding.setExpiresAt(null);
    }

    RoleBindingEntity saved = roleBindingRepository.save(systemBinding);
    roleBindingAudit.updated(saved, previousRole, previousExpiry);
    evictCachesForUser(userId);
    return mapRoleBindingEntityToApi(saved);
  }

  /** Update tenant user role. Updates user's role within a tenant. */
  @Transactional
  public RoleBinding updateTenantUserRole(UUID tenantId, UUID userId, RoleUpdateRequest request) {
    List<RoleBindingEntity> bindings =
        roleBindingRepository.findBySubjectTypeInAndSubjectId(SIGN_IN_SUBJECTS, userId.toString());

    // Find TENANT scope binding for this tenant
    RoleBindingEntity tenantBinding =
        bindings.stream()
            .filter(
                b ->
                    RoleScopeType.TENANT.equals(b.getScopeType())
                        && tenantId.equals(b.getScopeId()))
            .findFirst()
            .orElseThrow(
                () ->
                    new RuntimeException(
                        "No tenant role binding found for user: "
                            + userId
                            + " in tenant: "
                            + tenantId));

    Instant expiresAt = request.getExpiresAt() != null ? request.getExpiresAt().toInstant() : null;
    idpUserRepository
        .findById(userId)
        .ifPresent(
            user ->
                requireExpiryForOwnTenantRole(
                    user.getExternalId(), RoleScopeType.TENANT, expiresAt));

    roleAssignmentPolicy.requireAssignable(request.getRoleName(), RoleScopeType.TENANT, tenantId);

    String previousRole = tenantBinding.getRoleName();
    Instant previousExpiry = tenantBinding.getExpiresAt();
    tenantBinding.setRoleName(request.getRoleName());
    tenantBinding.setExpiresAt(expiresAt);

    RoleBindingEntity saved = roleBindingRepository.save(tenantBinding);
    roleBindingAudit.updated(saved, previousRole, previousExpiry);
    evictCachesForUser(userId);
    return mapRoleBindingEntityToApi(saved);
  }

  private RoleBindingList persistBulkRoleBindings(RoleBindingBulkCreate request) {
    List<RoleBindingEntity> entities = new ArrayList<>();
    UUID createdBy = resolveCurrentUserIdOrNull();
    List<String> externalIds = new ArrayList<>();
    Set<UUID> createdIds = new HashSet<>();
    Map<UUID, Instant> previousExpiries = new HashMap<>();
    for (RoleBindingCreateItem item : request.getBindings()) {
      validateBindingCreateItem(item);
      RoleBindingSubjectType subjectType =
          RoleBindingSubjectType.valueOf(item.getSubjectType().name());
      RoleScopeType scopeType = RoleScopeType.valueOf(item.getScopeType().name());
      roleAssignmentPolicy.requireAssignable(item.getRoleName(), scopeType, item.getScopeId());
      // Callers name a user by the identity provider's ID, and a service account by that ID or its
      // client ID. Bindings are stored against the idp_users row, which is what the
      // user_role_bindings view joins on.
      String subjectId = item.getSubjectId();
      if (SIGN_IN_SUBJECTS.contains(subjectType)) {
        IdpUserEntity subject = resolveSubject(subjectType, subjectId);
        externalIds.add(subject.getExternalId());
        requireExpiryForOwnTenantRole(
            subject.getExternalId(),
            scopeType,
            item.getExpiresAt() != null ? item.getExpiresAt().toInstant() : null);
        subjectId = subject.getId().toString();
      }
      // Requests carry no scope ID for the system scope. It is stored as the system tenant.
      UUID scopeId =
          scopeType == RoleScopeType.SYSTEM
              ? UUID.fromString(Constants.SYSTEM_ID)
              : item.getScopeId();

      RoleBindingEntity entity =
          findBinding(subjectType, subjectId, item.getRoleName(), scopeType, scopeId)
              .orElseGet(RoleBindingEntity::new);
      if (entity.getId() == null) {
        entity.setId(UUID.randomUUID());
        createdIds.add(entity.getId());
        entity.setRoleName(item.getRoleName());
        entity.setSubjectType(subjectType);
        entity.setSubjectId(subjectId);
        entity.setScopeType(scopeType);
        entity.setScopeId(scopeId);
        entity.setCreatedBy(createdBy);
        entity.setCreatedAt(Instant.now());
      } else {
        previousExpiries.putIfAbsent(entity.getId(), entity.getExpiresAt());
      }
      entity.setExpiresAt(item.getExpiresAt() != null ? item.getExpiresAt().toInstant() : null);
      entities.add(entity);
    }
    List<RoleBindingEntity> saved = roleBindingRepository.saveAll(entities);
    for (RoleBindingEntity binding : saved) {
      if (createdIds.contains(binding.getId())) {
        roleBindingAudit.created(binding);
      } else {
        roleBindingAudit.updated(
            binding, binding.getRoleName(), previousExpiries.get(binding.getId()));
      }
    }
    externalIds.forEach(this::evictCachesForExternalId);
    RoleBindingList result = new RoleBindingList();
    result.setItems(
        saved.stream().map(this::mapRoleBindingEntityToApi).collect(Collectors.toList()));
    result.setTotal(saved.size());
    return result;
  }

  /**
   * Rejects a permanent tenant role that a caller gives themselves, when the edition wants such
   * access to be temporary.
   *
   * @param subjectExternalId identity provider ID of the user who receives the role
   */
  public void requireExpiryForOwnTenantRole(
      String subjectExternalId, RoleScopeType scopeType, Instant expiresAt) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (scopeType == RoleScopeType.SYSTEM
        || auth == null
        || !(auth.getPrincipal() instanceof UserPrincipal caller)
        || !caller.id().equals(subjectExternalId)
        || !authorizationService.ownTenantRolesMustExpire(caller.id())) {
      return;
    }
    if (expiresAt == null || !expiresAt.isAfter(Instant.now())) {
      throw new IllegalArgumentException(
          "A system administrator who takes a tenant role needs an expiry date in the future");
    }
  }

  private Optional<RoleBindingEntity> findBinding(
      RoleBindingSubjectType subjectType,
      String subjectId,
      String roleName,
      RoleScopeType scopeType,
      UUID scopeId) {
    return roleBindingRepository.findBySubjectTypeAndSubjectId(subjectType, subjectId).stream()
        .filter(
            b ->
                roleName.equals(b.getRoleName())
                    && scopeType == b.getScopeType()
                    && Objects.equals(scopeId, b.getScopeId()))
        .findFirst();
  }

  /** Permission and tenant caches are keyed by the identity provider's user ID. */
  private void evictCachesForExternalId(String externalId) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      evictNow(externalId);
      return;
    }
    // A request that runs before the commit would cache the old bindings again.
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            evictNow(externalId);
          }
        });
  }

  private void evictNow(String externalId) {
    authorizationService.evictCacheForUser(externalId);
    authorizationService.evictCacheForExternalId(externalId);
  }

  private void evictCachesForUser(UUID userId) {
    idpUserRepository
        .findById(userId)
        .map(IdpUserEntity::getExternalId)
        .ifPresent(this::evictCachesForExternalId);
  }

  private static void validateBindingCreateItem(RoleBindingCreateItem item) {
    if (RoleBindingCreateItem.SubjectTypeEnum.USER.equals(item.getSubjectType())
        && !UuidUtils.isValidUUID(item.getSubjectId())) {
      throw new RuntimeException("Invalid subject ID format: must be a valid UUID");
    }
    if (RoleBindingCreateItem.SubjectTypeEnum.SERVICE_ACCOUNT.equals(item.getSubjectType())
        && (item.getSubjectId() == null || item.getSubjectId().isBlank())) {
      throw new IllegalArgumentException("subjectId is required: the service account's client ID");
    }
    if (RoleBindingCreateItem.ScopeTypeEnum.TENANT.equals(item.getScopeType())
        && item.getScopeId() == null) {
      throw new RuntimeException("scope_id is required for TENANT scope");
    }
    if (RoleBindingCreateItem.ScopeTypeEnum.SYSTEM.equals(item.getScopeType())
        && item.getScopeId() != null) {
      throw new RuntimeException("scope_id must be null for SYSTEM scope");
    }
  }

  private static UUID resolveCurrentUserIdOrNull() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth != null && auth.getPrincipal() instanceof UserPrincipal p) {
      try {
        return UUID.fromString(p.id());
      } catch (IllegalArgumentException ignored) {
        return null;
      }
    }
    return null;
  }

  private RoleBinding mapRoleBindingEntityToApi(RoleBindingEntity entity) {
    RoleBinding b = new RoleBinding();
    b.setId(entity.getId());
    b.setRoleName(entity.getRoleName());
    b.setSubjectType(subjectTypeToApi(entity.getSubjectType()));
    b.setSubjectId(entity.getSubjectId());
    b.setScopeType(scopeTypeToApi(entity.getScopeType()));
    b.setScopeId(entity.getScopeId());
    b.setExpiresAt(
        entity.getExpiresAt() != null ? entity.getExpiresAt().atOffset(ZoneOffset.UTC) : null);
    b.setCreatedAt(entity.getCreatedAt().atOffset(ZoneOffset.UTC));
    return b;
  }

  private static String subjectTypeToApi(RoleBindingSubjectType subjectType) {
    return switch (subjectType) {
      case USER -> RoleBindingCreateItem.SubjectTypeEnum.USER.getValue();
      case GROUP -> RoleBindingCreateItem.SubjectTypeEnum.GROUP.getValue();
      case SERVICE_ACCOUNT -> RoleBindingCreateItem.SubjectTypeEnum.SERVICE_ACCOUNT.getValue();
    };
  }

  private static String scopeTypeToApi(RoleScopeType scopeType) {
    return switch (scopeType) {
      case SYSTEM -> RoleBindingCreateItem.ScopeTypeEnum.SYSTEM.getValue();
      case TENANT -> RoleBindingCreateItem.ScopeTypeEnum.TENANT.getValue();
      case TENANT_GLOBAL -> RoleBindingCreateItem.ScopeTypeEnum.TENANT_GLOBAL.getValue();
    };
  }

  /**
   * Finds the idp_users row a binding is stored against, creating it on first use.
   *
   * @throws IllegalArgumentException if the subject does not exist or is of the other type
   */
  private IdpUserEntity resolveSubject(RoleBindingSubjectType subjectType, String subjectId) {
    if (subjectType == RoleBindingSubjectType.SERVICE_ACCOUNT
        && !UuidUtils.isValidUUID(subjectId)) {
      return findOrCreateServiceAccountByClientId(subjectId);
    }
    IdpUserEntity subject = findOrCreateIdpUser(subjectId);
    boolean serviceAccount = OidcUserService.isServiceAccountUsername(subject.getUsername());
    if (serviceAccount != (subjectType == RoleBindingSubjectType.SERVICE_ACCOUNT)) {
      throw new IllegalArgumentException(
          serviceAccount
              ? "Subject is a service account; use subjectType service_account: " + subjectId
              : "Subject is not a service account: " + subjectId);
    }
    return subject;
  }

  private IdpUserEntity findOrCreateServiceAccountByClientId(String clientId) {
    OidcIdentityProviderEntity idp = requireOidcProvider();
    OidcMetadata metadata = idp.getOidcMetadata();
    OidcUserInfo info =
        oidcUserService.getServiceAccount(
            clientId,
            metadata.resolveServerIssuerUri(),
            metadata.getClientId(),
            EncryptionUtil.decrypt(metadata.getClientSecret()));
    if (info == null) {
      throw new IllegalArgumentException(
          "No client with a service account found in the identity provider: " + clientId);
    }
    return findIdpUser(info.getSub()).orElseGet(() -> saveIdpUser(idp, info));
  }

  private Optional<IdpUserEntity> findIdpUser(String externalId) {
    return idpUserRepository.findAll().stream()
        .filter(u -> externalId.equals(u.getExternalId()))
        .findFirst();
  }

  /**
   * Create idp_user entry if it doesn't exist. This is needed when adding users from Keycloak to
   * system/tenant.
   */
  private IdpUserEntity findOrCreateIdpUser(String externalId) {
    Optional<IdpUserEntity> existing = findIdpUser(externalId);
    if (existing.isPresent()) {
      return existing.get();
    }

    OidcIdentityProviderEntity idp = requireOidcProvider();
    OidcMetadata oidcMetadata = idp.getOidcMetadata();
    OidcUserInfo userInfo =
        oidcUserService.getUserByExternalId(
            externalId,
            oidcMetadata.resolveServerIssuerUri(),
            oidcMetadata.getClientId(),
            EncryptionUtil.decrypt(oidcMetadata.getClientSecret()));

    if (userInfo == null) {
      throw new IllegalArgumentException(
          "Subject not found in the identity provider: " + externalId);
    }
    return saveIdpUser(idp, userInfo);
  }

  /** The first OIDC provider, with the credentials needed to look up its users. */
  private OidcIdentityProviderEntity requireOidcProvider() {
    IdentityProviderEntity idp =
        identityProviderRepository.findAll().stream()
            .filter(i -> i.getProtocol() != null && i.getProtocol().name().equals("OIDC"))
            .findFirst()
            .orElseThrow(() -> new RuntimeException("No OIDC identity provider found"));

    if (!(idp instanceof OidcIdentityProviderEntity oidcIdp)) {
      throw new RuntimeException("Identity provider is not an OIDC provider");
    }
    OidcMetadata oidcMetadata = oidcIdp.getOidcMetadata();
    if (oidcMetadata == null
        || oidcMetadata.getClientId() == null
        || oidcMetadata.getClientSecret() == null) {
      throw new RuntimeException("Identity provider credentials not configured for user lookup");
    }
    return oidcIdp;
  }

  private IdpUserEntity saveIdpUser(IdentityProviderEntity idp, OidcUserInfo userInfo) {
    IdpUserEntity idpUser = new IdpUserEntity();
    idpUser.setId(UUID.randomUUID());
    idpUser.setExternalId(userInfo.getSub());
    idpUser.setIdentityProviderId(idp.getId());
    idpUser.setUsername(userInfo.getPreferredUsername());
    idpUser.setEmail(userInfo.getEmail());
    idpUser.setDisplayName(userInfo.getName());
    idpUser.setCreatedAt(Instant.now());
    idpUser.setUpdatedAt(Instant.now());

    return idpUserRepository.save(idpUser);
  }

  /** Map UserRoleBindingViewEntity to API User model. */
  private User mapViewEntityToApi(UserRoleBindingViewEntity entity) {
    User user = new User();
    user.setUserId(entity.getUserId());
    user.setExternalId(entity.getExternalId());
    user.setIdentityProviderId(UUID.fromString(entity.getIdentityProviderId()));
    user.setUsername(entity.getUsername());
    user.setEmail(entity.getEmail());
    user.setDisplayName(entity.getDisplayName());
    user.setUserMetadata(entity.getUserMetadata());
    user.setUserCreatedAt(entity.getUserCreatedAt().atOffset(ZoneOffset.UTC));
    user.setUserUpdatedAt(entity.getUserUpdatedAt().atOffset(ZoneOffset.UTC));
    user.setRoleName(entity.getRoleName());
    user.setSubjectType(subjectTypeToApi(RoleBindingSubjectType.valueOf(entity.getSubjectType())));
    user.setScopeType(entity.getScopeType());
    user.setScopeId(entity.getScopeId());
    user.setExpiresAt(
        entity.getExpiresAt() != null ? entity.getExpiresAt().atOffset(ZoneOffset.UTC) : null);
    return user;
  }

  /** Map OidcUserInfo to API OidcUser model. */
  private OidcUser mapOidcUserToApi(OidcUserInfo userInfo) {
    OidcUser user = new OidcUser();
    user.setSub(userInfo.getSub());
    user.setPreferredUsername(userInfo.getPreferredUsername());
    user.setEmail(userInfo.getEmail());
    user.setName(userInfo.getName());
    return user;
  }
}
