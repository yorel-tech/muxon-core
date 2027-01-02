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
package com.yorel.muxon.tests.tenant;

import static com.yorel.muxon.tests.util.AccessTestUtil.as;
import static com.yorel.muxon.tests.util.AccessTestUtil.bind;
import static com.yorel.muxon.tests.util.AccessTestUtil.createTenant;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.RestConstants;
import io.restassured.path.json.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** A person who is admin of one tenant stays inside that tenant. */
public class TenantIsolationTests extends BaseIntegrationTest {

  private static final String TENANT_ADMIN = "tenantadmin@muxon.dev";

  private static String tenantId;
  private static String otherTenantId;
  private static String tenantAdminToken;

  @BeforeAll
  public static void setup() {
    accessToken = getAccessToken();
    tenantId = createTenant(accessToken);
    otherTenantId = createTenant(accessToken);
    tenantAdminToken = getAccessToken(TENANT_ADMIN, RestConstants.DEFAULT_PASSWORD);
    bind(accessToken, tenantId, "tenant:admin", "user", subjectOf(TENANT_ADMIN), null)
        .then()
        .statusCode(201);
  }

  private static String subjectOf(String username) {
    String keycloakAdmin =
        requestToken(
            "master",
            "grant_type=password",
            "client_id=admin-cli",
            "username=admin",
            "password=" + RestConstants.DEFAULT_PASSWORD);
    String users =
        keycloak(
            "-H",
            "Authorization: Bearer " + keycloakAdmin,
            "/admin/realms/muxon-dev/users?exact=true&username=" + username);
    return JsonPath.from(users).getString("[0].id");
  }

  @Test
  public void tenantAdminWorksInTheirOwnTenant() {
    as(tenantAdminToken).get("/tenants/{id}/vms", tenantId).then().statusCode(200);
    as(tenantAdminToken).get("/tenants/{id}/users", tenantId).then().statusCode(200);
  }

  @Test
  public void currentTenantFollowsTheSlug() {
    String name = nameOf(tenantId);
    as(tenantAdminToken)
        .get("/tenants/current?slug={slug}", name)
        .then()
        .statusCode(200)
        .body("id", equalTo(tenantId));
    // A system administrator has no role in the tenant, and can still open it.
    as(accessToken)
        .get("/tenants/current?slug={slug}", name)
        .then()
        .statusCode(200)
        .body("id", equalTo(tenantId));
    as(tenantAdminToken)
        .get("/tenants/current?slug={slug}", nameOf(otherTenantId))
        .then()
        .statusCode(404);
  }

  private static String nameOf(String id) {
    return as(accessToken).get("/tenants/{id}", id).jsonPath().getString("name");
  }

  @ParameterizedTest
  @CsvSource({"GET, /vms", "POST, /vms", "GET, /users", "POST, /users", "GET, /vpcs"})
  public void tenantAdminCannotReachAnotherTenant(String method, String path) {
    as(tenantAdminToken)
        .body("{}")
        .request(method, "/tenants/" + otherTenantId + path)
        .then()
        .statusCode(403);
  }

  @ParameterizedTest
  @CsvSource({
    "GET, /jobs",
    "GET, /jobs/{id}",
    "POST, /jobs/{id}/cancel",
    "GET, /platform/content-libraries",
    "POST, /platform/content-libraries",
    "PATCH, /platform/content-libraries/{id}",
    "DELETE, /platform/content-libraries/{id}",
    "DELETE, /platform/content-libraries/{id}/items/{id}",
    "GET, /platform/content-storages",
    "DELETE, /platform/content-storages/{id}",
  })
  public void tenantAdminCannotUseEndpointsSharedByAllTenants(String method, String path) {
    String url = path.replace("{id}", UUID.randomUUID().toString());
    as(tenantAdminToken).body("{}").request(method, url).then().statusCode(403);
    // The endpoint exists and is open to a system administrator.
    if (method.equals("GET")) {
      as(accessToken).get(url).then().statusCode(not(equalTo(403)));
    }
  }

  @Test
  public void onlySystemAdministratorsMoveVms() {
    String datacenter = UUID.randomUUID().toString();
    as(tenantAdminToken).get("/datacenters/{dc}/vm-moves", datacenter).then().statusCode(403);
    as(tenantAdminToken)
        .get("/datacenters/{dc}/vms/{vm}/move-targets", datacenter, UUID.randomUUID().toString())
        .then()
        .statusCode(403);
    as(tenantAdminToken)
        .body(Map.of("vmId", UUID.randomUUID().toString()))
        .post("/datacenters/{dc}/vm-moves", datacenter)
        .then()
        .statusCode(403);
    as(accessToken).get("/datacenters/{dc}/vm-moves", datacenter).then().statusCode(404);

    String broken = "/datacenters/{dc}/noncompliant-vms";
    Map<String, List<String>> one = Map.of("vmIds", List.of(UUID.randomUUID().toString()));
    as(tenantAdminToken).get(broken, datacenter).then().statusCode(403);
    as(tenantAdminToken).body(one).post(broken + "/fix", datacenter).then().statusCode(403);
    as(accessToken).get(broken, datacenter).then().statusCode(404);
    as(accessToken).body(one).post(broken + "/fix", datacenter).then().statusCode(404);
    as(accessToken).body("{\"vmIds\":[]}").post(broken + "/fix", datacenter).then().statusCode(400);
  }

  @Test
  public void tenantAdminKeepsEndpointsThatCheckTheTenantThemselves() {
    as(tenantAdminToken).get("/compute-profiles").then().statusCode(200);
    as(tenantAdminToken)
        .delete("/compute-profiles/{id}", UUID.randomUUID().toString())
        .then()
        .statusCode(404);
    String idpId =
        as(accessToken)
            .get("/tenants/{id}/users", tenantId)
            .jsonPath()
            .getString("items[0].identity_provider_id");
    as(tenantAdminToken)
        .get("/idps/{idpId}/users", idpId)
        .then()
        .statusCode(200)
        .body("items.preferred_username", hasItem(TENANT_ADMIN));
  }
}
