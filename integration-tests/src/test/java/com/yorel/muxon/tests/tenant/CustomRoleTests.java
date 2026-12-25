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

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ServiceAccount;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A role made of chosen permissions grants those and nothing else. */
public class CustomRoleTests extends BaseIntegrationTest {

  private final List<String> roleIds = new ArrayList<>();
  private String tenantId;
  private ServiceAccount account;

  @BeforeEach
  public void setup() {
    accessToken = getAccessToken();
    tenantId = createTenant(accessToken);
    account = ServiceAccount.create();
  }

  /** Other tests count the roles, so none may be left behind. */
  @AfterEach
  public void removeRoles() {
    var users = as(accessToken).get("/tenants/{id}/users", tenantId);
    for (String userId : users.jsonPath().<String>getList("items.user_id")) {
      as(accessToken).delete("/tenants/{id}/users/{userId}", tenantId, userId);
    }
    roleIds.forEach(id -> as(accessToken).delete("/roles/{id}", id).then().statusCode(204));
  }

  private String createRole(String name, String... permissions) {
    var response =
        as(accessToken)
            .body(
                """
                {"name": "%s", "scopeType": "tenant_global", "permissions": ["%s"]}
                """
                    .formatted(name, String.join("\", \"", permissions)))
            .post("/roles");
    assertStatusCode(response, 201);
    String id = response.jsonPath().getString("id");
    roleIds.add(id);
    return id;
  }

  private static String uniqueName() {
    return "role-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private void give(String role) {
    bind(accessToken, tenantId, role, "service_account", account.clientId(), null)
        .then()
        .statusCode(201);
  }

  @Test
  public void grantsItsPermissionsAndFollowsChanges() {
    String name = uniqueName();
    String roleId = createRole(name, "vm:read");
    as(accessToken)
        .get("/tenants/{id}/roles", tenantId)
        .then()
        .statusCode(200)
        .body("items.name", hasItem(name));

    give(name);

    as(account.token()).get("/tenants/{id}/vms", tenantId).then().statusCode(200);
    as(account.token()).body("{}").post("/tenants/{id}/vms", tenantId).then().statusCode(403);

    as(accessToken)
        .body("{\"permissions\": [\"vm:read\", \"vm:manage\"]}")
        .put("/roles/{id}", roleId)
        .then()
        .statusCode(200);
    // The empty request now gets past the permission check.
    as(account.token()).body("{}").post("/tenants/{id}/vms", tenantId).then().statusCode(400);

    as(accessToken).delete("/roles/{id}", roleId).then().statusCode(409);
  }

  @Test
  public void aDelegatedUserManagerCannotMakeAnAdministrator() {
    String name = uniqueName();
    createRole(name, "user:read", "user:manage", "vm:read");
    give(name);
    ServiceAccount other = ServiceAccount.create();

    bind(account.token(), tenantId, "tenant:admin", "service_account", other.clientId(), null)
        .then()
        .statusCode(403);
    bind(account.token(), tenantId, name, "service_account", other.clientId(), null)
        .then()
        .statusCode(201);
  }

  @Test
  public void badRolesAndBindingsAreRefused() {
    as(accessToken)
        .body(
            "{\"name\": \"bad\", \"scopeType\": \"tenant_global\","
                + " \"permissions\": [\"provider:manage\"]}")
        .post("/roles")
        .then()
        .statusCode(422);
    as(accessToken)
        .body(
            "{\"name\": \"tenant:admin\", \"scopeType\": \"system\","
                + " \"permissions\": [\"vm:read\"]}")
        .post("/roles")
        .then()
        .statusCode(409);
    bind(accessToken, tenantId, "no-such-role", "service_account", account.clientId(), null)
        .then()
        .statusCode(400);
    as(accessToken)
        .get("/tenants/{id}/users", tenantId)
        .then()
        .body("items.role_name", not(hasItem("no-such-role")));
    as(accessToken)
        .get("/permissions")
        .then()
        .statusCode(200)
        .body("items.action", hasItem("vm:read"));
  }
}
