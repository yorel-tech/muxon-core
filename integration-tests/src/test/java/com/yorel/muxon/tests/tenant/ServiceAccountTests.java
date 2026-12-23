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
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.RestConstants;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A Keycloak client signs in with its own secret and works inside the tenant it is bound to. */
public class ServiceAccountTests extends BaseIntegrationTest {

  private static final String OPERATOR = "workload:operator";

  private static String clientId;
  private static String accountToken;

  private String tenantId;

  @BeforeAll
  public static void setup() {
    accessToken = getAccessToken();
    clientId = "ci-" + UUID.randomUUID().toString().substring(0, 8);
    String secret = UUID.randomUUID().toString();
    String keycloakAdmin =
        requestToken(
            "master",
            "grant_type=password",
            "client_id=admin-cli",
            "username=admin",
            "password=" + RestConstants.DEFAULT_PASSWORD);
    keycloak(
        "-H",
        "Authorization: Bearer " + keycloakAdmin,
        "-H",
        "Content-Type: application/json",
        "-d",
        """
        {"clientId": "%s", "secret": "%s", "publicClient": false,
         "serviceAccountsEnabled": true, "standardFlowEnabled": false}
        """
            .formatted(clientId, secret),
        "/admin/realms/muxon-dev/clients");
    accountToken =
        requestToken(
            "muxon-dev",
            "grant_type=client_credentials",
            "client_id=" + clientId,
            "client_secret=" + secret);
  }

  @BeforeEach
  public void newTenant() {
    tenantId = createTenant(accessToken);
  }

  private int listVms(String tenant) {
    return as(accountToken).get("/tenants/{id}/vms", tenant).statusCode();
  }

  @Test
  public void roleAppliesInTheBoundTenantOnly() {
    String otherTenantId = createTenant(accessToken);
    assertEquals(403, listVms(tenantId));

    bind(accessToken, tenantId, OPERATOR, "service_account", clientId, null).then().statusCode(201);

    assertEquals(200, listVms(tenantId));
    assertEquals(403, listVms(otherTenantId));
    // An operator may create VMs: the empty request gets past the permission check.
    as(accountToken).body("{}").post("/tenants/{id}/vms", tenantId).then().statusCode(400);
    as(accountToken).body("{}").post("/tenants/{id}/vms", otherTenantId).then().statusCode(403);
    as(accountToken).get("/tenants/{id}/users", tenantId).then().statusCode(403);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/jobs",
        "/compute-profiles",
        "/platform/content-libraries",
        "/datacenters",
        "/tenants"
      })
  public void tenantRoleDoesNotReachEndpointsOutsideTheTenant(String path) {
    bind(accessToken, tenantId, "tenant:admin", "service_account", clientId, null)
        .then()
        .statusCode(201);
    as(accountToken).get(path).then().statusCode(403);
  }

  @Test
  public void everyBindingOfAnAccountCounts() {
    String secondTenantId = createTenant(accessToken);
    bind(accessToken, tenantId, OPERATOR, "service_account", clientId, null);
    bind(accessToken, secondTenantId, "workload:user", "service_account", clientId, null);

    assertEquals(200, listVms(tenantId));
    assertEquals(200, listVms(secondTenantId));
    as(accountToken).body("{}").post("/tenants/{id}/vms", secondTenantId).then().statusCode(403);
  }

  @Test
  public void expiredRoleGrantsNothing() {
    String yesterday = Instant.now().minus(1, ChronoUnit.DAYS).toString();
    bind(accessToken, tenantId, OPERATOR, "service_account", clientId, yesterday)
        .then()
        .statusCode(201);
    assertEquals(403, listVms(tenantId));
  }

  @Test
  public void removedAccountLosesAccess() {
    bind(accessToken, tenantId, OPERATOR, "service_account", clientId, null);
    assertEquals(200, listVms(tenantId));

    var users = as(accessToken).get("/tenants/{id}/users", tenantId);
    users.then().statusCode(200).body("items.subject_type", hasItem("service_account"));
    String userId = users.jsonPath().getString("items[0].user_id");
    as(accessToken).delete("/tenants/{id}/users/{userId}", tenantId, userId).then().statusCode(204);

    assertEquals(403, listVms(tenantId));
  }

  @Test
  public void wrongAccountsAreRejected() {
    bind(accessToken, tenantId, OPERATOR, "service_account", "no-such-client", null)
        .then()
        .statusCode(400)
        .body("code", equalTo("BAD_REQUEST"));

    bind(accessToken, tenantId, OPERATOR, "service_account", clientId, null);
    String externalId =
        as(accessToken)
            .get("/tenants/{id}/users", tenantId)
            .jsonPath()
            .getString("items[0].external_id");
    bind(accessToken, tenantId, OPERATOR, "user", externalId, null).then().statusCode(400);
  }
}
