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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import authztest.fixtures.valid.FixtureController;
import com.yorel.muxon.plugins.PluginManifest.Route;
import com.yorel.muxon.services.plugin.PluginRoutes;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;

class PermissionInterceptorTest {

  private static final UserPrincipal USER = new UserPrincipal("ext-1", "alice", List.of());

  private final AuthorizationService authz = mock(AuthorizationService.class);
  private final PermissionInterceptor interceptor =
      new PermissionInterceptor(authz, PermissionRegistry.coreOnly());

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private static HandlerMethod handler(String name) throws NoSuchMethodException {
    return new HandlerMethod(new FixtureController(), FixtureController.class.getMethod(name));
  }

  private static void authenticate() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(USER, null));
  }

  private MockHttpServletResponse call(String method, String uri, String handlerName)
      throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    boolean proceed =
        interceptor.preHandle(
            new MockHttpServletRequest(method, uri), response, handler(handlerName));
    if (proceed) {
      response.setStatus(200);
    }
    return response;
  }

  @Test
  void publicEndpointNeedsNoAuthentication() throws Exception {
    assertEquals(200, call("GET", "/api/v1/fixture/public", "publicHandler").getStatus());
    verifyNoInteractions(authz);
  }

  @Test
  void authenticatedOnlyRequiresPrincipalButNoPermission() throws Exception {
    assertEquals(401, call("GET", "/api/v1/fixture/me", "authenticatedHandler").getStatus());

    authenticate();
    assertEquals(200, call("GET", "/api/v1/fixture/me", "authenticatedHandler").getStatus());
    verifyNoInteractions(authz);
  }

  @Test
  void permissionOnTenantPathIsCheckedInThatTenant() throws Exception {
    authenticate();
    when(authz.isAllowedForTenant(USER, "vpc:manage", "t-1")).thenReturn(true);

    assertEquals(200, call("POST", "/api/v1/tenants/t-1/fixture", "tenantHandler").getStatus());
    assertEquals(403, call("POST", "/api/v1/tenants/t-2/fixture", "tenantHandler").getStatus());
  }

  @Test
  void anyPermissionPassesWhenOneActionIsHeld() throws Exception {
    authenticate();
    when(authz.isAllowed(eq(USER), eq("provider:manage"), eq(Scope.SYSTEM), any()))
        .thenReturn(true);

    assertEquals(200, call("POST", "/api/v1/fixture/system", "systemHandler").getStatus());
    verify(authz).isAllowed(eq(USER), eq("datacenter:manage"), eq(Scope.SYSTEM), any());
  }

  @Test
  void missingPermissionIsForbidden() throws Exception {
    authenticate();

    MockHttpServletResponse response = call("POST", "/api/v1/fixture/system", "systemHandler");

    assertEquals(403, response.getStatus());
    assertEquals("Insufficient permissions", response.getErrorMessage());
  }

  @Test
  void unmarkedHandlerIsDeniedEvenWhenAuthenticated() throws Exception {
    authenticate();
    assertEquals(403, call("GET", "/api/v1/fixture/unmarked", "unmarkedHandler").getStatus());
    verifyNoInteractions(authz);
  }

  @Test
  void handlerWithTwoMarkersIsDenied() throws Exception {
    assertEquals(403, call("GET", "/api/v1/fixture/twice", "twiceMarkedHandler").getStatus());
  }

  @Test
  void unknownActionIsDeniedWithoutConsultingRoles() throws Exception {
    authenticate();
    when(authz.isAllowed(any(), anyString(), any(), any())).thenReturn(true);

    assertEquals(403, call("GET", "/api/v1/fixture/plugin", "pluginHandler").getStatus());
    verifyNoInteractions(authz);
  }

  @Test
  void tenantIdExtraction() {
    assertEquals("t-1", PermissionInterceptor.extractTenantIdFromPath("/api/v1/tenants/t-1/vpcs"));
    assertEquals(null, PermissionInterceptor.extractTenantIdFromPath("/api/v1/tenants/t-1"));
    assertEquals(null, PermissionInterceptor.extractTenantIdFromPath("/api/v1/tenants/current"));
    assertEquals(null, PermissionInterceptor.extractTenantIdFromPath("/api/v1/datacenters"));
    assertFalse(
        "t-1".equals(PermissionInterceptor.extractTenantIdFromPath("/api/v1/admin/tenants/t-1/x")));
    assertTrue(PermissionInterceptor.extractTenantIdFromPath(null) == null);
  }

  @Test
  void aPluginRouteNeedsThePermissionOfItsManifest() throws Exception {
    UUID tenant = UUID.randomUUID();
    PermissionRegistry registry = PermissionRegistry.coreOnly();
    registry.register(
        "plugin:report",
        List.of(
            new PermissionDefinition("report:read", "", Permission.Scope.TENANT),
            new PermissionDefinition("report:admin", "", Permission.Scope.SYSTEM)));
    PluginRoutes routes = mock(PluginRoutes.class);
    PermissionInterceptor withPlugins = new PermissionInterceptor(authz, registry);
    withPlugins.setPluginRoutes(routes);
    HandlerMethod handler = handler("pluginRouteHandler");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/plugins/report/a");

    MockHttpServletResponse anonymous = new MockHttpServletResponse();
    assertFalse(withPlugins.preHandle(request, anonymous, handler));
    assertEquals(401, anonymous.getStatus());

    authenticate();
    when(routes.find(any())).thenReturn(Optional.empty());
    MockHttpServletResponse unknown = new MockHttpServletResponse();
    assertFalse(withPlugins.preHandle(request, unknown, handler));
    assertEquals(404, unknown.getStatus());

    when(routes.find(any()))
        .thenReturn(
            Optional.of(
                new PluginRoutes.Match(
                    null, new Route("GET", "/a", true, "report:read"), Map.of(), tenant)));
    MockHttpServletResponse refused = new MockHttpServletResponse();
    assertFalse(withPlugins.preHandle(request, refused, handler));
    assertEquals(403, refused.getStatus());
    when(authz.isAllowedForTenant(USER, "report:read", tenant.toString())).thenReturn(true);
    assertTrue(withPlugins.preHandle(request, new MockHttpServletResponse(), handler));

    registry.markUnavailable("plugin:report");
    assertFalse(withPlugins.preHandle(request, new MockHttpServletResponse(), handler));
  }
}
