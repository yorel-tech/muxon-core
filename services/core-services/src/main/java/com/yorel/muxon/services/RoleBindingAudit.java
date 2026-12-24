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

import com.yorel.muxon.api.enums.RoleScopeType;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.RoleBindingEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Records who gave, changed or removed a role. Call it in the transaction that does so. */
@Component
public class RoleBindingAudit {

  private final AuditService auditService;
  private final IdpUserRepository idpUserRepository;
  private final TenantRepository tenantRepository;

  public RoleBindingAudit(
      AuditService auditService,
      IdpUserRepository idpUserRepository,
      TenantRepository tenantRepository) {
    this.auditService = auditService;
    this.idpUserRepository = idpUserRepository;
    this.tenantRepository = tenantRepository;
  }

  public void created(RoleBindingEntity binding) {
    log("role_binding:create", binding, details(binding));
  }

  public void updated(
      RoleBindingEntity binding, String previousRoleName, Instant previousExpiresAt) {
    Map<String, Object> details = details(binding);
    details.put("previousRoleName", previousRoleName);
    details.put("previousExpiresAt", text(previousExpiresAt));
    log("role_binding:update", binding, details);
  }

  public void deleted(RoleBindingEntity binding) {
    log("role_binding:delete", binding, details(binding));
  }

  private void log(String action, RoleBindingEntity binding, Map<String, Object> details) {
    TenantEntity tenant =
        binding.getScopeType() == RoleScopeType.TENANT && binding.getScopeId() != null
            ? tenantRepository.findById(binding.getScopeId()).orElse(null)
            : null;
    auditService.logAction(action, currentUser(details), tenant, binding.getId(), details);
  }

  /** The IDs are repeated here because the entry outlives the tenant and the users it names. */
  private static Map<String, Object> details(RoleBindingEntity binding) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("roleName", binding.getRoleName());
    details.put("subjectType", text(binding.getSubjectType()));
    details.put("subjectId", binding.getSubjectId());
    details.put("scopeType", text(binding.getScopeType()));
    details.put("scopeId", text(binding.getScopeId()));
    details.put("expiresAt", text(binding.getExpiresAt()));
    return details;
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private IdpUserEntity currentUser(Map<String, Object> details) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !(auth.getPrincipal() instanceof UserPrincipal caller)) {
      return null;
    }
    details.put("actorExternalId", caller.id());
    return idpUserRepository.findByExternalId(caller.id()).stream().findFirst().orElse(null);
  }
}
