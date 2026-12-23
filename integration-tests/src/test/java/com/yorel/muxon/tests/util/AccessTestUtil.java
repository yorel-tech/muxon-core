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
package com.yorel.muxon.tests.util;

import static io.restassured.RestAssured.given;

import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.util.UUID;

/** Creates tenants and gives accounts a role in them. */
public final class AccessTestUtil {

  private AccessTestUtil() {}

  public static RequestSpecification as(String token) {
    return given().header("Authorization", "Bearer " + token).contentType("application/json");
  }

  public static String createTenant(String adminToken) {
    Response response =
        as(adminToken)
            .body(
                "{\"name\": \"access-%s\"}".formatted(UUID.randomUUID().toString().substring(0, 8)))
            .post("/tenants");
    response.then().statusCode(201);
    return response.jsonPath().getString("id");
  }

  /**
   * Bind a role in a tenant.
   *
   * @param subjectType {@code user} or {@code service_account}
   * @param subjectId the identity provider's user ID, or a service account's client ID
   * @param expiresAt ISO timestamp, or null for no expiry
   */
  public static Response bind(
      String adminToken,
      String tenantId,
      String role,
      String subjectType,
      String subjectId,
      String expiresAt) {
    return as(adminToken)
        .body(
            """
            {"bindings": [{"roleName": "%s", "subjectType": "%s", "subjectId": "%s",
                           "scopeType": "tenant", "scopeId": "%s", "expiresAt": %s}]}
            """
                .formatted(
                    role,
                    subjectType,
                    subjectId,
                    tenantId,
                    expiresAt == null ? "null" : "\"" + expiresAt + "\""))
        .post("/tenants/{tenantId}/users", tenantId);
  }
}
