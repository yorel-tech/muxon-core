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

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.RestConstants;
import io.restassured.path.json.JsonPath;
import java.util.UUID;

/** Users made directly in Keycloak, as an identity provider administrator would. */
public final class KeycloakUsers extends BaseIntegrationTest {

  /** A user's Keycloak ID and a sign-in token. */
  public record User(String id, String token) {}

  private KeycloakUsers() {}

  static String adminToken() {
    return requestToken(
        "master",
        "grant_type=password",
        "client_id=admin-cli",
        "username=admin",
        "password=" + RestConstants.DEFAULT_PASSWORD);
  }

  public static User create() {
    String name = "user-" + UUID.randomUUID().toString().substring(0, 8);
    String password = UUID.randomUUID().toString();
    request(
        "POST",
        "",
        """
        {"username": "%s", "enabled": true, "emailVerified": true, "email": "%s@example.com",
         "firstName": "Test", "lastName": "User",
         "credentials": [{"type": "password", "value": "%s", "temporary": false}]}
        """
            .formatted(name, name, password));
    String found =
        keycloak(
            "-H",
            "Authorization: Bearer " + adminToken(),
            "/admin/realms/muxon-dev/users?exact=true&username=" + name);
    return new User(JsonPath.from(found).getString("[0].id"), getAccessToken(name, password));
  }

  public static void disable(User user) {
    request("PUT", "/" + user.id(), "{\"enabled\": false}");
  }

  private static void request(String method, String path, String json) {
    keycloak(
        "-X",
        method,
        "-H",
        "Authorization: Bearer " + adminToken(),
        "-H",
        "Content-Type: application/json",
        "-d",
        json,
        "/admin/realms/muxon-dev/users" + path);
  }
}
