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
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.KeycloakUsers;
import io.restassured.response.Response;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A script calls the API with a token instead of signing in. */
public class ApiTokenTests extends BaseIntegrationTest {

  private String tenantId;
  private KeycloakUsers.User user;

  @BeforeEach
  public void setup() {
    accessToken = getAccessToken();
    tenantId = createTenant(accessToken);
    user = KeycloakUsers.create();
    bind(accessToken, tenantId, "workload:operator", "user", user.id(), null)
        .then()
        .statusCode(201);
  }

  private Response createToken(String signIn) {
    return as(signIn).body("{\"name\": \"ci\"}").post("/me/api-tokens");
  }

  private int listVms(String token, String tenant) {
    return as(token).get("/tenants/{id}/vms", tenant).statusCode();
  }

  @Test
  public void actsAsItsOwnerUntilRevoked() {
    Response created = createToken(user.token());
    created.then().statusCode(201).body("token", startsWith("mxn_"));
    String token = created.jsonPath().getString("token");
    String id = created.jsonPath().getString("apiToken.id");

    org.junit.jupiter.api.Assertions.assertEquals(200, listVms(token, tenantId));
    org.junit.jupiter.api.Assertions.assertEquals(403, listVms(token, createTenant(accessToken)));
    as(token).get("/providers").then().statusCode(403);
    as(user.token())
        .get("/me/api-tokens")
        .then()
        .statusCode(200)
        .body("items.id", hasItem(id))
        .body("items[0].token", nullValue());

    // A token must not be able to renew or multiply itself.
    createToken(token).then().statusCode(403);
    as(token).get("/me/api-tokens").then().statusCode(403);

    as(user.token()).delete("/me/api-tokens/{id}", id).then().statusCode(204);
    org.junit.jupiter.api.Assertions.assertEquals(401, listVms(token, tenantId));
  }

  @Test
  public void anAdministratorSeesAndRevokesEveryToken() {
    Response created = createToken(user.token());
    String id = created.jsonPath().getString("apiToken.id");

    as(user.token()).get("/api-tokens").then().statusCode(403);
    as(accessToken).get("/api-tokens").then().statusCode(200).body("items.id", hasItem(id));
    as(accessToken).delete("/api-tokens/{id}", id).then().statusCode(204);
    as(accessToken).get("/api-tokens").then().body("items.id", not(hasItem(id)));
    org.junit.jupiter.api.Assertions.assertEquals(
        401, listVms(created.jsonPath().getString("token"), tenantId));
  }

  @Test
  public void aDisabledOwnerLosesTheToken() {
    String token = createToken(user.token()).jsonPath().getString("token");

    // Not used yet, so Muxon has no earlier answer about the account.
    KeycloakUsers.disable(user);

    org.junit.jupiter.api.Assertions.assertEquals(401, listVms(token, tenantId));
  }

  @Test
  public void expiryIsLimitedToAYear() {
    String tooLate = Instant.now().plus(400, ChronoUnit.DAYS).toString();
    as(user.token())
        .body("{\"name\": \"ci\", \"expiresAt\": \"" + tooLate + "\"}")
        .post("/me/api-tokens")
        .then()
        .statusCode(400);
    org.junit.jupiter.api.Assertions.assertEquals(401, listVms("mxn_unknown", tenantId));
  }
}
