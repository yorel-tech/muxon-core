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

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.AccessTestUtil;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import io.restassured.response.Response;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Blueprints through the API: create, deploy as a stack, and the errors a user can run into. */
public class BlueprintTests extends BaseIntegrationTest {

  private static final String YAML =
      """
      formatVersion: 1
      inputs:
        servers: {type: integer, title: Servers, default: 2, maximum: 3}
      resources:
        web:
          type: vm
          count: ${input.servers}
          profile: Small
          disks: [{sizeGb: 10}]
      """;

  private static String blueprintsPath;
  private static String tenantId;
  private static String grantId;

  @BeforeAll
  static void setUp() {
    accessToken = getAccessToken();
    ProviderTestUtil.setup(environment, accessToken);
    tenantId = AccessTestUtil.createTenant(accessToken);
    blueprintsPath = "/tenants/" + tenantId + "/blueprints";
    Response datacenter =
        ProviderTestUtil.createMockDatacenter(
            ProviderTestUtil.generateUniqueDatacenterName(), "Datacenter for blueprint tests");
    assertStatusCode(datacenter, 201);
    Response grant =
        ProviderTestUtil.createTenantDatacenterGrant(
            tenantId, datacenter.jsonPath().getString("id"));
    assertStatusCode(grant, 201);
    grantId = grant.jsonPath().getString("id");
  }

  private static Response create(String name, String definition) {
    return AccessTestUtil.as(accessToken)
        .body(Map.of("name", name, "definition", definition))
        .post(blueprintsPath);
  }

  private static Response deploy(String blueprintId, String stack, Map<String, Object> inputs) {
    return AccessTestUtil.as(accessToken)
        .body(Map.of("tenantDatacenterGrantId", grantId, "stackName", stack, "inputs", inputs))
        .post(blueprintsPath + "/" + blueprintId + "/deploy");
  }

  @Test
  void createsDeploysAndDeletesABlueprint() {
    Response created = create("web-farm", YAML);
    assertStatusCode(created, 201);
    created
        .then()
        .body("inputs", hasSize(1))
        .body("inputs[0].name", equalTo("servers"))
        .body("inputs[0].type", equalTo("integer"))
        .body("inputs[0].default", equalTo(2))
        .body("inputs[0].required", equalTo(false));
    String id = created.jsonPath().getString("id");
    assertStatusCode(create("web-farm", YAML), 409);

    Response deployed = deploy(id, "farm", Map.of("servers", 3));
    assertStatusCode(deployed, 202);
    deployed
        .then()
        .body("vms.name", equalTo(List.of("farm-web-1", "farm-web-2", "farm-web-3")))
        .body("vms.status", equalTo(List.of("PENDING", "PENDING", "PENDING")));
    AccessTestUtil.as(accessToken)
        .get("/tenants/" + tenantId + "/vms")
        .then()
        .statusCode(200)
        .body("items.name", hasItem("farm-web-3"));
    assertStatusCode(deploy(id, "farm", Map.of()), 409);

    assertStatusCode(AccessTestUtil.as(accessToken).delete(blueprintsPath + "/" + id), 204);
    assertStatusCode(AccessTestUtil.as(accessToken).get(blueprintsPath + "/" + id), 404);
  }

  @Test
  void explainsWhatIsWrong() {
    Response unknownField = create("wrong", YAML.replace("profile:", "profil:"));
    assertStatusCode(unknownField, 400);
    unknownField.then().body("message", equalTo("resources.web.profil is not a known field"));

    String id = create("limits-" + UUID.randomUUID(), YAML).jsonPath().getString("id");
    Response tooMany = deploy(id, "many", Map.of("servers", 4));
    assertStatusCode(tooMany, 400);
    tooMany.then().body("message", containsString("inputs.servers must be at most 3"));
    assertStatusCode(deploy(id, "not a name", Map.of()), 400);
  }

  @Test
  void anotherTenantCannotReachABlueprint() {
    String id = create("private-" + UUID.randomUUID(), YAML).jsonPath().getString("id");
    String other = AccessTestUtil.createTenant(accessToken);

    AccessTestUtil.as(accessToken)
        .get("/tenants/" + other + "/blueprints/" + id)
        .then()
        .statusCode(404);
    AccessTestUtil.as(accessToken)
        .get("/tenants/" + other + "/blueprints")
        .then()
        .statusCode(200)
        .body("", hasSize(0));
  }
}
