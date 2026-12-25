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
package com.yorel.muxon.web;

import com.yorel.muxon.common.EntityNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Checks that the networking objects and stacks named in a {@code /api/v1/tenants/{tenantId}/...}
 * path belong to that tenant and to each other, before the handler runs. An object that does not is
 * reported as not found, the same as one that does not exist.
 *
 * <p>Objects named in a request body are checked by the service that uses them.
 */
@Component
public class TenantResourceInterceptor implements HandlerInterceptor {

  private final TenantResources tenantResources;

  public TenantResourceInterceptor(TenantResources tenantResources) {
    this.tenantResources = tenantResources;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (!(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)
            instanceof Map<?, ?> path)
        || !path.containsKey(TenantResources.TENANT_ID)) {
      return true;
    }
    for (TenantResources.Type type : TenantResources.Type.values()) {
      if (path.containsKey(type.variable())
          && !tenantResources.exists(type, variable -> id(path, variable))) {
        throw new EntityNotFoundException(
            type.label() + " not found: " + id(path, type.variable()));
      }
    }
    return true;
  }

  private static UUID id(Map<?, ?> path, String variable) {
    Object value = path.get(variable);
    return value == null ? null : UUID.fromString(value.toString());
  }
}
