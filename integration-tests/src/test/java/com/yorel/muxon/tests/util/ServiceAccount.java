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
import java.util.UUID;

/** A new Keycloak client with a service account, signed in with its own secret. */
public record ServiceAccount(String clientId, String token) {

  public static ServiceAccount create() {
    return Keycloak.createServiceAccount("ci-" + UUID.randomUUID().toString().substring(0, 8));
  }

  /** Gives access to the protected Keycloak helpers of the base test. */
  private static final class Keycloak extends BaseIntegrationTest {

    static ServiceAccount createServiceAccount(String clientId) {
      String secret = UUID.randomUUID().toString();
      admin(
          "/admin/realms/muxon-dev/clients",
          """
          {"clientId": "%s", "secret": "%s", "publicClient": false,
           "serviceAccountsEnabled": true, "standardFlowEnabled": false}
          """
              .formatted(clientId, secret));
      return new ServiceAccount(
          clientId,
          requestToken(
              "muxon-dev",
              "grant_type=client_credentials",
              "client_id=" + clientId,
              "client_secret=" + secret));
    }

    private static void admin(String path, String json) {
      keycloak(
          "-H",
          "Authorization: Bearer " + KeycloakUsers.adminToken(),
          "-H",
          "Content-Type: application/json",
          "-d",
          json,
          path);
    }
  }
}
