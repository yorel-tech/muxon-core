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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.services.AuthorizationServiceImpl;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

/**
 * Built-in role x endpoint matrix: one read and one write per area of the endpoint-to-action
 * mapping, evaluated through the real handler markers, {@link PermissionInterceptor} and the OSS
 * {@link AuthorizationServiceImpl}. Only the role-binding repository is mocked.
 */
class AuthorizationMatrixTest {

  private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
  private static final UUID OTHER_TENANT = UUID.fromString("00000000-0000-0000-0000-0000000000b2");

  private static final String SA = RoleRegistry.SYSTEM_ADMIN;
  private static final String TA = RoleRegistry.TENANT_ADMIN;
  private static final String OP = RoleRegistry.WORKLOAD_OPERATOR;
  private static final String US = RoleRegistry.WORKLOAD_USER;
  private static final List<String> ROLES = List.of(SA, TA, OP, US);

  // Allowed-role sets.
  private static final Set<String> SYSTEM_ONLY = Set.of(SA);
  private static final Set<String> ADMINS = Set.of(SA, TA);
  private static final Set<String> NOT_USER = Set.of(SA, TA, OP);
  private static final Set<String> EVERYONE = Set.of(SA, TA, OP, US);

  private static Map<RequestMappingInfo, HandlerMethod> handlers;

  /** method, path pattern, roles allowed. */
  private static final Object[][] ROWS = {
    // infrastructure (system)
    {"GET", "/api/v1/datacenters", SYSTEM_ONLY},
    {"POST", "/api/v1/datacenters", SYSTEM_ONLY},
    {"GET", "/api/v1/datacenters/{datacenterId}/fabric-networks", SYSTEM_ONLY},
    {"POST", "/api/v1/datacenters/{datacenterId}/fabric-networks", SYSTEM_ONLY},
    {"GET", "/api/v1/datacenters/{datacenterId}/public-ip-pools", SYSTEM_ONLY},
    {"POST", "/api/v1/datacenters/{datacenterId}/public-ip-pools", SYSTEM_ONLY},
    {"GET", "/api/v1/datacenters/{datacenterId}/network-edge-nodes", SYSTEM_ONLY},
    {"POST", "/api/v1/datacenters/{datacenterId}/network-edge-nodes", SYSTEM_ONLY},
    {"GET", "/api/v1/datacenters/{datacenterId}/network-capabilities", SYSTEM_ONLY},
    {"PUT", "/api/v1/datacenters/{datacenterId}/network-capabilities", SYSTEM_ONLY},
    {"GET", "/api/v1/providers/{providerId}/nodes", SYSTEM_ONLY},
    {"POST", "/api/v1/providers/{providerId}/nodes", SYSTEM_ONLY},
    {"GET", "/api/v1/node-clusters/{clusterId}", SYSTEM_ONLY},
    {"DELETE", "/api/v1/node-clusters/{clusterId}", SYSTEM_ONLY},
    {"GET", "/api/v1/providers", SYSTEM_ONLY},
    {"GET", "/api/v1/providers/{providerId}/node-addresses", SYSTEM_ONLY},
    {"POST", "/api/v1/providers", SYSTEM_ONLY},
    {"GET", "/api/v1/provider-storage", SYSTEM_ONLY},
    {"POST", "/api/v1/provider-storage/sync-all", SYSTEM_ONLY},
    {
      "GET",
      "/api/v1/datacenters/{datacenterId}/fabric-networks/{fabricNetworkId}/proxmox-readiness",
      SYSTEM_ONLY
    },
    {"GET", "/api/v1/storage-classes", SYSTEM_ONLY},
    {"POST", "/api/v1/storage-classes", SYSTEM_ONLY},
    {"GET", "/api/v1/storage-overrides", SYSTEM_ONLY},
    {"POST", "/api/v1/storage-overrides", SYSTEM_ONLY},
    {"GET", "/api/v1/providers/{providerId}/network-operations", SYSTEM_ONLY},
    {"POST", "/api/v1/providers/{providerId}/network-operations/reconcile", SYSTEM_ONLY},
    {"GET", "/api/v1/admin/tenants/{tenantId}/network-policy", SYSTEM_ONLY},
    {"PUT", "/api/v1/admin/tenants/{tenantId}/network-policy", SYSTEM_ONLY},
    // tenant actions on paths that name no tenant: a role in one tenant is not enough
    {"GET", "/api/v1/jobs", SYSTEM_ONLY},
    {"GET", "/api/v1/jobs/{jobId}", SYSTEM_ONLY},
    {"POST", "/api/v1/jobs/{jobId}/cancel", SYSTEM_ONLY},
    {"GET", "/api/v1/platform/content-libraries", SYSTEM_ONLY},
    {"POST", "/api/v1/platform/content-libraries", SYSTEM_ONLY},
    {"DELETE", "/api/v1/platform/content-libraries/{libraryId}/items/{itemId}", SYSTEM_ONLY},
    {"GET", "/api/v1/platform/content-storages", SYSTEM_ONLY},
    {"DELETE", "/api/v1/platform/content-storages/{contentStorageId}", SYSTEM_ONLY},
    // the same, where the handler checks the tenant itself
    {"GET", "/api/v1/compute-profiles", EVERYONE},
    {"DELETE", "/api/v1/compute-profiles/{profileId}", ADMINS},
    {"GET", "/api/v1/idps/{idpId}/users", ADMINS},
    {"GET", "/api/v1/tasks", SYSTEM_ONLY},
    {"POST", "/api/v1/tasks", SYSTEM_ONLY},
    {"GET", "/api/v1/roles", SYSTEM_ONLY},
    {"GET", "/api/system/init/idpsettings", SYSTEM_ONLY},
    {"POST", "/api/system/init/system-admin", SYSTEM_ONLY},
    // tenant networking
    {"GET", "/api/v1/tenants/{tenantId}/vpcs", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs", ADMINS},
    {"PUT", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}", ADMINS},
    {"DELETE", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/subnets", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/subnets", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/subnets/{subnetId}/access", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/subnets/{subnetId}/access", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/route-tables", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/route-tables", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/security-groups", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/security-groups", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/nat-gateways", EVERYONE},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/vpn-tunnels", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/vpn-tunnels", ADMINS},
    {"PATCH", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/vpn-tunnels/{vpnTunnelId}", ADMINS},
    {"DELETE", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/vpn-tunnels/{vpnTunnelId}", ADMINS},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/internet-gateway", ADMINS},
    // The forms for VMs and blueprints offer the datacenters of the tenant, and everyone in the
    // tenant sees its quotas.
    {"GET", "/api/v1/tenants/{tenantId}/datacenters", EVERYONE},
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/storage-classes", EVERYONE},
    {"PUT", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}", SYSTEM_ONLY},
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/load-balancers", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/load-balancers", ADMINS},
    {
      "GET",
      "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/subnets/{subnetId}/prefix-delegations",
      EVERYONE
    },
    {
      "POST",
      "/api/v1/tenants/{tenantId}/vpcs/{vpcId}/subnets/{subnetId}/prefix-delegations",
      ADMINS
    },
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/network-capabilities", EVERYONE},
    // tenant activity
    {"GET", "/api/v1/tenants/{tenantId}/jobs", EVERYONE},
    {"GET", "/api/v1/tenants/{tenantId}/jobs/{jobId}", EVERYONE},
    // stacks
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/stacks", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/stacks", NOT_USER},
    {"DELETE", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/stacks/{stackId}", NOT_USER},
    {
      "PUT",
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/stacks/{stackId}/lease",
      NOT_USER
    },
    {"PUT", "/api/v1/tenants/{tenantId}/vms/{vmId}/lease", NOT_USER},
    {"DELETE", "/api/v1/tenants/{tenantId}/vms/{vmId}/lease", NOT_USER},
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/stacks/{stackId}/vms", EVERYONE},
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups", NOT_USER},
    {
      "GET",
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups/{groupId}",
      EVERYONE
    },
    {
      "PUT",
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups/{groupId}",
      NOT_USER
    },
    {
      "DELETE",
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups/{groupId}",
      NOT_USER
    },
    {
      "PUT",
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups/{groupId}/vms/{vmId}",
      NOT_USER
    },
    {
      "DELETE",
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/placement-groups/{groupId}/vms/{vmId}",
      NOT_USER
    },
    {"GET", "/api/v1/datacenters/{datacenterId}/hardware", SYSTEM_ONLY},
    {"GET", "/api/v1/datacenters/{datacenterId}/device-types", SYSTEM_ONLY},
    {"POST", "/api/v1/datacenters/{datacenterId}/device-types", SYSTEM_ONLY},
    {"PUT", "/api/v1/datacenters/{datacenterId}/device-types/{deviceTypeId}", SYSTEM_ONLY},
    {"DELETE", "/api/v1/datacenters/{datacenterId}/device-types/{deviceTypeId}", SYSTEM_ONLY},
    {"GET", "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/hardware-types", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/vms/{vmId}/devices", NOT_USER},
    {"DELETE", "/api/v1/tenants/{tenantId}/vms/{vmId}/devices/{slot}", NOT_USER},
    {"GET", "/api/v1/tenants/{tenantId}/blueprints", EVERYONE},
    {"POST", "/api/v1/tenants/{tenantId}/blueprints", ADMINS},
    {"PUT", "/api/v1/tenants/{tenantId}/blueprints/{blueprintId}", ADMINS},
    {"DELETE", "/api/v1/tenants/{tenantId}/blueprints/{blueprintId}", ADMINS},
    {"POST", "/api/v1/tenants/{tenantId}/blueprints/{blueprintId}/deploy", NOT_USER},
    // tenant roles and content
    {"GET", "/api/v1/tenants/{tenantId}/roles", ADMINS},
    {"POST", "/api/v1/tenants/{tenantId}/content-libraries", ADMINS},
    // monitoring
    {"GET", "/api/v1/alerts", SYSTEM_ONLY},
    {"POST", "/api/v1/alerts/{alertId}/acknowledge", SYSTEM_ONLY},
    {"GET", "/api/v1/alert-notification-settings", SYSTEM_ONLY},
    {"PUT", "/api/v1/alert-notification-settings", SYSTEM_ONLY},
    {"POST", "/api/v1/alert-notification-settings/test", SYSTEM_ONLY},
    {"GET", "/api/v1/tenants/{tenantId}/vms/{vmId}/metrics", EVERYONE},
    // caller-only and public
    {"GET", "/api/v1/me/capabilities", EVERYONE},
    {"GET", "/api/v1/me/temporary-roles", EVERYONE},
    {"GET", "/api/v1/tenants/{tenantId}/role-changes", ADMINS},
    {"GET", "/api/v1/tenants/{tenantId}/overview", EVERYONE},
    {"GET", "/api/v1/system-overview", SYSTEM_ONLY},
    {"GET", "/api/v1/tenants/current", EVERYONE},
    {"GET", "/api/v1/ui/extensions", EVERYONE},
  };

  private final UserRoleBindingViewRepository repo = mock(UserRoleBindingViewRepository.class);
  private final PermissionRegistry registry = PermissionRegistry.coreOnly();
  private final PermissionInterceptor interceptor =
      new PermissionInterceptor(
          new AuthorizationServiceImpl(
              repo,
              new RoleRegistry(registry),
              registry,
              Caffeine.newBuilder().build(),
              mock(CacheChanges.class)),
          registry);

  @BeforeAll
  static void scan() {
    handlers = HandlerMappingScanner.scan("com.yorel.muxon");
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  static Stream<Arguments> matrix() {
    List<Arguments> out = new ArrayList<>();
    for (Object[] row : ROWS) {
      for (String role : ROLES) {
        @SuppressWarnings("unchecked")
        Set<String> allowed = (Set<String>) row[2];
        out.add(Arguments.of(role, row[0], row[1], allowed.contains(role)));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} {1} {2} -> allowed={3}")
  @MethodSource("matrix")
  void builtInRoleAccess(String role, String method, String pattern, boolean allowed)
      throws Exception {
    assertEquals(allowed ? 200 : 403, statusFor(role, TENANT, method, pattern));
  }

  @ParameterizedTest(name = "{0} cannot use tenant endpoints of another tenant")
  @MethodSource("tenantRoles")
  void tenantRolesDoNotReachOtherTenants(String role) throws Exception {
    assertEquals(403, statusFor(role, OTHER_TENANT, "GET", "/api/v1/tenants/{tenantId}/vpcs"));
  }

  static Stream<String> tenantRoles() {
    return Stream.of(TA, OP, US);
  }

  @Test
  void serviceAccountUsesItsRoleInItsOwnTenantOnly() throws Exception {
    String vms = "/api/v1/tenants/{tenantId}/vms";
    assertEquals(200, serviceAccountStatus(OP, TENANT, "POST", vms));
    assertEquals(200, serviceAccountStatus(OP, TENANT, "GET", vms));
    assertEquals(403, serviceAccountStatus(OP, OTHER_TENANT, "POST", vms));
    assertEquals(403, serviceAccountStatus(OP, OTHER_TENANT, "GET", vms));
    assertEquals(403, serviceAccountStatus(US, TENANT, "POST", vms));
  }

  @ParameterizedTest(name = "service account with a tenant role cannot {0} {1}")
  @CsvSource({
    "GET, /api/v1/jobs",
    "POST, /api/v1/jobs/{jobId}/cancel",
    "GET, /api/v1/compute-profiles",
    "DELETE, /api/v1/compute-profiles/{profileId}",
    "GET, /api/v1/datacenters",
  })
  void serviceAccountTenantRoleDoesNotReachEndpointsOutsideTheTenant(String method, String pattern)
      throws Exception {
    assertEquals(403, serviceAccountStatus(TA, TENANT, method, pattern));
  }

  private int serviceAccountStatus(String role, UUID requestTenant, String method, String pattern)
      throws Exception {
    UserRoleBindingViewEntity b = binding("ext-" + role, role);
    b.setSubjectType("SERVICE_ACCOUNT");
    return statusFor(b, requestTenant, method, pattern);
  }

  private int statusFor(String role, UUID requestTenant, String method, String pattern)
      throws Exception {
    return statusFor(binding("ext-" + role, role), requestTenant, method, pattern);
  }

  private int statusFor(
      UserRoleBindingViewEntity binding, UUID requestTenant, String method, String pattern)
      throws Exception {
    HandlerMethod handler = find(method, pattern);
    UserPrincipal user =
        new UserPrincipal(binding.getExternalId(), binding.getRoleName(), List.of());
    when(repo.findByExternalId(user.id())).thenReturn(List.of(binding));
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(user, null));

    String uri =
        pattern
            .replace("{tenantId}", requestTenant.toString())
            .replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
    MockHttpServletResponse response = new MockHttpServletResponse();
    boolean proceed =
        interceptor.preHandle(new MockHttpServletRequest(method, uri), response, handler);
    return proceed ? 200 : response.getStatus();
  }

  private static UserRoleBindingViewEntity binding(String externalId, String role) {
    UserRoleBindingViewEntity b = new UserRoleBindingViewEntity();
    b.setExternalId(externalId);
    b.setRoleName(role);
    b.setSubjectType("USER");
    if (SA.equals(role)) {
      b.setScopeType("SYSTEM");
    } else {
      b.setScopeType("TENANT");
      b.setScopeId(TENANT);
    }
    return b;
  }

  private static HandlerMethod find(String method, String pattern) {
    RequestMethod m = RequestMethod.valueOf(method);
    HandlerMethod found =
        handlers.entrySet().stream()
            .filter(e -> e.getKey().getPatternValues().contains(pattern))
            .filter(e -> e.getKey().getMethodsCondition().getMethods().contains(m))
            .map(Map.Entry::getValue)
            .findFirst()
            .orElse(null);
    assertNotNull(found, "no handler for " + method + " " + pattern);
    return found;
  }
}
