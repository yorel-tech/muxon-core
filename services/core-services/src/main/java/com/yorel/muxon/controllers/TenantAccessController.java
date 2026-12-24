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
package com.yorel.muxon.controllers;

import com.yorel.muxon.auth.AuthenticatedOnly;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.services.TenantAccessService;
import com.yorel.muxon.services.TenantAccessService.RoleChange;
import com.yorel.muxon.services.TenantAccessService.TemporaryRole;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TenantAccessController {

  private static final int MAX_CHANGES = 100;

  private final TenantAccessService tenantAccessService;

  public TenantAccessController(TenantAccessService tenantAccessService) {
    this.tenantAccessService = tenantAccessService;
  }

  /** The caller's own roles in a tenant that have an end. */
  @GetMapping("/me/temporary-roles")
  @AuthenticatedOnly
  public ResponseEntity<Map<String, List<TemporaryRole>>> getMyTemporaryRoles(
      @AuthenticationPrincipal UserPrincipal caller, @RequestParam UUID tenantId) {
    return ResponseEntity.ok(
        Map.of("items", tenantAccessService.temporaryRolesOf(caller, tenantId)));
  }

  /** The latest changes to who has a role in the tenant, newest first. */
  @GetMapping("/tenants/{tenantId}/role-changes")
  @RequiresPermission(Permission.Actions.USER_READ)
  public ResponseEntity<Map<String, List<RoleChange>>> listRoleChanges(
      @PathVariable UUID tenantId, @RequestParam(defaultValue = "10") int size) {
    int limit = Math.clamp(size, 1, MAX_CHANGES);
    return ResponseEntity.ok(Map.of("items", tenantAccessService.roleChanges(tenantId, limit)));
  }
}
