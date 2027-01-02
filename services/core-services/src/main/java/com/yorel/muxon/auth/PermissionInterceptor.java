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
package com.yorel.muxon.auth;

import com.yorel.muxon.services.plugin.PluginRoutes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Enforces the authorization marker of every API handler before it runs.
 *
 * <ul>
 *   <li>{@link PublicEndpoint}: allowed.
 *   <li>{@link AuthenticatedOnly}: requires an authenticated principal.
 *   <li>{@link RequiresPermission} / {@link RequiresAnyPermission}: requires the action, checked in
 *       the tenant of a {@code /api/v1/tenants/{tenantId}/...} path, otherwise for the whole
 *       platform. {@link AllowsTenantRoles} accepts a role held in any tenant instead.
 *   <li>{@link PluginRoute}: requires the permission of the route in the manifest of the plugin.
 *   <li>No marker, or more than one: denied with HTTP 403 (deny by default).
 * </ul>
 */
@Component
public class PermissionInterceptor implements HandlerInterceptor {

  private static final Logger log = LoggerFactory.getLogger(PermissionInterceptor.class);
  private static final String PATTERN_V1 = "/api/v1/tenants/{tenantId}/**";

  private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();
  private final AuthorizationService authorizationService;
  private final PermissionRegistry permissionRegistry;
  private PluginRoutes pluginRoutes;

  public PermissionInterceptor(
      AuthorizationService authorizationService, PermissionRegistry permissionRegistry) {
    this.authorizationService = authorizationService;
    this.permissionRegistry = permissionRegistry;
  }

  @Autowired
  void setPluginRoutes(PluginRoutes pluginRoutes) {
    this.pluginRoutes = pluginRoutes;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws Exception {
    if (!(handler instanceof HandlerMethod handlerMethod)) {
      return true; // static resources and other non-controller handlers
    }

    AuthorizationMarkers.Resolution resolution = AuthorizationMarkers.resolve(handlerMethod);
    if (!resolution.isValid()) {
      log.warn(
          "Denying {} {}: handler {} has {} authorization markers (exactly one required)",
          request.getMethod(),
          request.getRequestURI(),
          AuthorizationMarkers.describe(handlerMethod),
          resolution.markers().size());
      response.sendError(HttpServletResponse.SC_FORBIDDEN, "Insufficient permissions");
      return false;
    }

    AuthorizationMarkers.Marker marker = resolution.single();
    if (marker.kind() == AuthorizationMarkers.Kind.PUBLIC) {
      return true;
    }

    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal user)) {
      response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
      return false;
    }

    if (marker.kind() == AuthorizationMarkers.Kind.AUTHENTICATED_ONLY) {
      return true;
    }

    if (marker.kind() == AuthorizationMarkers.Kind.PLUGIN_ROUTE) {
      return isPluginRouteAllowed(user, request, response);
    }

    String tenantId = extractTenantIdFromPath(request.getRequestURI());
    boolean anyTenant = AuthorizationMarkers.allowsTenantRoles(handlerMethod);
    for (String action : marker.actions()) {
      if (permissionRegistry.isAvailable(action)
          && isActionAllowed(user, action, tenantId, anyTenant)) {
        return true;
      }
    }

    response.sendError(HttpServletResponse.SC_FORBIDDEN, "Insufficient permissions");
    return false;
  }

  private boolean isPluginRouteAllowed(
      UserPrincipal user, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    PluginRoutes.Match match = pluginRoutes.find(request).orElse(null);
    if (match == null) {
      response.sendError(HttpServletResponse.SC_NOT_FOUND, "Not found");
      return false;
    }
    String action = match.route().permission();
    String tenantId = match.tenantId() == null ? null : match.tenantId().toString();
    if (permissionRegistry.isAvailable(action) && isActionAllowed(user, action, tenantId, false)) {
      return true;
    }
    response.sendError(HttpServletResponse.SC_FORBIDDEN, "Insufficient permissions");
    return false;
  }

  private boolean isActionAllowed(
      UserPrincipal user, String action, String tenantId, boolean anyTenant) {
    if (tenantId != null) {
      return authorizationService.isAllowedForTenant(user, action, tenantId);
    }
    if (anyTenant) {
      return authorizationService.isAllowedInAnyTenant(user, action);
    }
    return authorizationService.isAllowed(user, action, Scope.SYSTEM, null);
  }

  /**
   * If the path is a tenant-scoped path ({@code /api/v1/tenants/{tenantId}/...}), returns the
   * tenantId segment; otherwise returns null.
   */
  static String extractTenantIdFromPath(String path) {
    if (path == null) {
      return null;
    }
    if (path.equals("/api/v1/tenants")
        || path.startsWith("/api/v1/tenants/current")
        || path.startsWith("/api/v1/tenants?")) {
      return null;
    }
    if (PATH_MATCHER.match(PATTERN_V1, path)) {
      String[] parts = path.split("/");
      // Exactly /api/v1/tenants/{tenantId} (tenant CRUD) uses system-scoped permissions;
      // do not treat as tenant-scoped path (would check only TENANT role bindings).
      if (parts.length == 5) {
        return null;
      }
      return parts.length >= 5 ? parts[4] : null;
    }
    return null;
  }
}
