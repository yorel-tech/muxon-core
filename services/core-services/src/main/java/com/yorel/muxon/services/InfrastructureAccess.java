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
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Decides whether the caller may see the infrastructure behind a tenant's resources. */
@Component
public class InfrastructureAccess {

  private final AuthorizationService authorizationService;

  public InfrastructureAccess(AuthorizationService authorizationService) {
    this.authorizationService = authorizationService;
  }

  /** {@code node:read} is a system action, so a role in a tenant never grants it. */
  public boolean isAllowed() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
        && authentication.getPrincipal() instanceof UserPrincipal user
        && authorizationService.isAllowed(
            user, Permission.NODE_READ.getAction(), Scope.SYSTEM, null);
  }
}
