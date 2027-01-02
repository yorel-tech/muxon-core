/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.services.plugin.PluginRoutes.Match;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PluginRoutesTest {

  private static final String TENANT = "6b1a5e5c-8f1d-4f7e-9d43-0a2f4c1f7b11";

  private final PluginRoutes routes =
      new PluginRoutes(
          TestPlugins.active(
              TestPlugins.plugin("report", false, "api"), TestPlugins.plugin("silent", false)));

  @Test
  void findsTheRouteOfTheScopeWithItsValues() {
    Match tenant =
        routes
            .search("GET", "/api/v1/tenants/" + TENANT + "/plugins/report/items/a%20b")
            .orElseThrow();
    assertEquals("report:read", tenant.route().permission());
    assertEquals(UUID.fromString(TENANT), tenant.tenantId());
    assertEquals(Map.of("id", "a b"), tenant.pathValues());

    Match system = routes.search("GET", "/api/v1/plugins/report/items/1").orElseThrow();
    assertEquals("report:admin", system.route().permission());
    assertNull(system.tenantId());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/api/v1/plugins/other/items/1",
        "/api/v1/plugins/report/items",
        "/api/v1/plugins/report/items/1/",
        "/api/v1/plugins/report/items//1",
        "/api/v1/plugins/report/",
        "/api/v1/plugins/silent/items/1",
        "/api/v1/tenants/current/plugins/report/items/1",
        "/api/v1/tenants/1-1-1-1-1/plugins/report/items/1"
      })
  void anythingElseIsNotARoute(String path) {
    assertTrue(routes.search("GET", path).isEmpty());
  }

  @Test
  void theMethodHasToFit() {
    assertTrue(routes.search("DELETE", "/api/v1/plugins/report/items/1").isEmpty());
    assertTrue(routes.search("HEAD", "/api/v1/plugins/report/items/1").isEmpty());
  }
}
