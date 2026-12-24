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
package com.yorel.muxon.tests.identity;

import static com.yorel.muxon.tests.util.AccessTestUtil.as;
import static com.yorel.muxon.tests.util.AccessTestUtil.bind;
import static com.yorel.muxon.tests.util.AccessTestUtil.createTenant;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.tests.BaseIntegrationTest;
import io.restassured.response.Response;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Accounts created in Muxon are Keycloak users that can sign in. */
public class LocalAccountTests extends BaseIntegrationTest {

  private static final String PASSWORD = "First-Passw0rd";

  private String username;
  private String accountId;

  @BeforeAll
  public static void setup() {
    accessToken = getAccessToken();
  }

  @BeforeEach
  public void newAccount() {
    username = "local-" + UUID.randomUUID().toString().substring(0, 8);
    Response response = create(accessToken, username, false);
    response.then().statusCode(201).body("source", equalTo("local"));
    accountId = response.jsonPath().getString("id");
  }

  private static Response create(String token, String name, boolean temporary) {
    return as(token)
        .body(
            """
            {"username": "%s", "email": "%s@muxon.test", "firstName": "Local", "lastName": "Person",
             "password": "%s", "temporary": %s}
            """
                .formatted(name, name, PASSWORD, temporary))
        .post("/accounts");
  }

  private void assertCannotSignIn(String password) {
    assertThrows(RuntimeException.class, () -> getAccessToken(username, password));
  }

  @Test
  public void createdAccountSignsInAndIsListed() {
    String token = getAccessToken(username, PASSWORD);
    as(token).get("/tenants").then().statusCode(403);
    as(accessToken)
        .queryParam("q", username)
        .get("/accounts")
        .then()
        .statusCode(200)
        .body("items", hasSize(1))
        .body("items.username", hasItem(username))
        .body("total", equalTo(1));
    create(accessToken, username, false).then().statusCode(409);
  }

  @Test
  public void temporaryPasswordMustBeChangedAtFirstSignIn() {
    username = "temp-" + UUID.randomUUID().toString().substring(0, 8);
    create(accessToken, username, true).then().statusCode(201);
    assertCannotSignIn(PASSWORD);
  }

  @Test
  public void disabledAccountCannotSignInUntilEnabled() {
    as(accessToken)
        .body("{\"enabled\": false}")
        .patch("/accounts/{id}", accountId)
        .then()
        .statusCode(200)
        .body("enabled", equalTo(false))
        .body("firstName", equalTo("Local"));
    assertCannotSignIn(PASSWORD);

    as(accessToken)
        .body("{\"enabled\": true}")
        .patch("/accounts/{id}", accountId)
        .then()
        .statusCode(200);
    getAccessToken(username, PASSWORD);
  }

  @Test
  public void newPasswordReplacesTheOldOne() {
    as(accessToken)
        .body("{\"password\": \"Second-Passw0rd\", \"temporary\": false}")
        .put("/accounts/{id}/password", accountId)
        .then()
        .statusCode(204);
    assertCannotSignIn(PASSWORD);
    getAccessToken(username, "Second-Passw0rd");
  }

  @Test
  public void deletedAccountLosesItsRoles() {
    String tenantId = createTenant(accessToken);
    bind(accessToken, tenantId, "workload:user", "user", accountId, null).then().statusCode(201);
    String token = getAccessToken(username, PASSWORD);
    as(token).get("/tenants/{id}/vms", tenantId).then().statusCode(200);

    as(accessToken).delete("/accounts/{id}", accountId).then().statusCode(204);

    as(token).get("/tenants/{id}/vms", tenantId).then().statusCode(403);
    as(accessToken).get("/tenants/{id}/users", tenantId).then().body("items", hasSize(0));
    as(accessToken).delete("/accounts/{id}", accountId).then().statusCode(404);
  }

  @Test
  public void onlyPlatformAdministratorsManageAccounts() {
    String tenantId = createTenant(accessToken);
    bind(accessToken, tenantId, "tenant:admin", "user", accountId, null).then().statusCode(201);
    String token = getAccessToken(username, PASSWORD);
    create(token, "other-" + username, false).then().statusCode(403);
    as(token).get("/accounts").then().statusCode(403);
    as(token).get("/directory").then().statusCode(403);
  }

  @Test
  public void ownAccountCannotBeDeleted() {
    String adminId =
        as(accessToken)
            .queryParam("q", "admin@muxon.dev")
            .get("/accounts")
            .jsonPath()
            .getString("items.find { it.username == 'admin@muxon.dev' }.id");
    as(accessToken).delete("/accounts/{id}", adminId).then().statusCode(400);
  }
}
