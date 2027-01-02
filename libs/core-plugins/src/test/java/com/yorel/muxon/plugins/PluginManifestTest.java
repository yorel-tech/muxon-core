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
package com.yorel.muxon.plugins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.plugins.PluginManifest.InvalidManifestException;
import com.yorel.muxon.plugins.PluginManifest.Route;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PluginManifestTest {

  private final Map<String, Object> metadata =
      new HashMap<>(Map.of("name", "report", "version", "1.0.0"));
  private final Map<String, Object> spec =
      new HashMap<>(
          Map.of(
              "grpc", Map.of("address", "report:9100"),
              "capabilities", List.of(Map.of("type", "directory-reader"))));

  private PluginManifest parse() {
    return PluginManifest.parse(
        Map.of(
            "apiVersion", "platform.io/v1", "kind", "Plugin", "metadata", metadata, "spec", spec));
  }

  private InvalidManifestException refused(String... parts) {
    InvalidManifestException e = assertThrows(InvalidManifestException.class, this::parse);
    for (String part : parts) {
      assertTrue(e.getMessage().contains(part), e.getMessage());
    }
    return e;
  }

  private void api(Map<?, ?>... routes) {
    spec.put(
        "permissions",
        List.of(
            Map.of("action", "report:read", "scope", "TENANT", "description", "Read"),
            Map.of("action", "report:admin", "scope", "SYSTEM", "description", "All")));
    spec.put(
        "capabilities",
        List.of(Map.of("type", "api", "config", Map.of("routes", List.of(routes)))));
  }

  private static Map<String, String> route(
      String method, String path, String scope, String permission) {
    return Map.of("method", method, "path", path, "scope", scope, "permission", permission);
  }

  @Test
  void aSmallManifestHasDefaults() {
    PluginManifest manifest = parse();

    assertEquals("report", manifest.displayName());
    assertEquals(1, manifest.contract());
    assertEquals("report:9100", manifest.address());
    assertTrue(manifest.declares("directory-reader"));
    assertFalse(manifest.capabilities().getFirst().optional());
  }

  @Test
  void missingPartsAreIncompleteAndWrongValuesAreNot() {
    metadata.remove("name");
    assertTrue(refused("metadata.name is missing").incomplete());
    metadata.put("name", "report");
    spec.remove("capabilities");
    assertTrue(refused("spec.capabilities").incomplete());
    spec.put("capabilities", List.of(Map.of("type", "root-access")));
    assertFalse(refused("root-access").incomplete());
  }

  @Test
  void valuesOfTheWrongTypeAreRefusedAndDoNotBreakTheParser() {
    spec.put("capabilities", "api");
    spec.put("permissions", Map.of());
    spec.put("grpc", "report:9100");
    refused("spec.capabilities must be a list", "spec.permissions must be a list", "spec.grpc");
  }

  @Test
  void bothDeploymentModesAreRefused() {
    spec.put("image", "registry.example.com/report:1");
    refused("two deployment modes");
  }

  @ParameterizedTest
  @ValueSource(strings = {"muxon.core", "Report", "a b", "-a", "a_b", "../a", "a,CN=b"})
  void aNameThatIsNotSafeIsRefused(String name) {
    metadata.put("name", name);
    refused("metadata.name");
  }

  @Test
  void theKindOfMuxonIsReserved() {
    spec.put(
        "capabilities",
        List.of(Map.of("type", "resource-provider", "config", Map.of("kinds", List.of("vm")))));
    refused("'vm' is reserved");
  }

  @Test
  void overlappingRoutesAreNamed() {
    api(
        route("GET", "/items/{id}", "TENANT", "report:read"),
        route("GET", "/items/latest", "TENANT", "report:read"));
    refused("GET /items/{id} and GET /items/latest overlap");
  }

  @Test
  void routesThatDifferInMethodScopeOrLengthDoNotOverlap() {
    api(
        route("GET", "/items/{id}", "TENANT", "report:read"),
        route("DELETE", "/items/{id}", "TENANT", "report:read"),
        route("GET", "/items/{id}", "SYSTEM", "report:admin"),
        route("GET", "/items/{id}/lines", "TENANT", "report:read"),
        route("GET", "/prices/{id}", "TENANT", "report:read"));
    assertEquals(5, parse().routes().size());
  }

  @Test
  void aRouteNeedsAPermissionOfThePluginInItsScope() {
    api(route("GET", "/items", "TENANT", "report:admin"));
    refused("/items needs a permission of this plugin");
    api(route("GET", "/items", "SYSTEM", "vm:read"));
    refused("not vm:read");
  }

  @ParameterizedTest
  @ValueSource(strings = {"items", "/", "/items/", "/a//b", "/../admin", "/a/%2e", "/{Id}", "/a?b"})
  void aPathThatIsNotPlainIsRefused(String path) {
    api(route("GET", path, "TENANT", "report:read"));
    refused("is not a path");
  }

  @Test
  void aPathGivesItsValues() {
    Route route = new Route("GET", "/items/{id}/lines/{line}", true, "report:read");

    assertEquals(
        Optional.of(Map.of("id", "a b", "line", "2")),
        route.match(List.of("items", "a b", "lines", "2")));
    assertEquals(Optional.empty(), route.match(List.of("items", "1", "rows", "2")));
    assertEquals(Optional.empty(), route.match(List.of("items", "1")));
  }

  @Test
  void onlyWorkloadRolesCanGetAPermission() {
    spec.put(
        "permissions",
        List.of(
            Map.of(
                "action", "report:read",
                "scope", "TENANT",
                "description", "Read",
                "roles", List.of("workload:user"))));
    assertEquals(Set.of("workload:user"), parse().permissions().getFirst().roles());
    spec.put(
        "permissions",
        List.of(
            Map.of(
                "action", "report:read",
                "scope", "TENANT",
                "description", "Read",
                "roles", List.of("system:admin"))));
    refused("can name only the roles");
  }

  @Test
  void aPageNeedsAGroupOfItsNavigation() {
    Map<String, Object> module =
        new HashMap<>(Map.of("id", "items", "place", "tenant-navigation", "group", "Platform"));
    spec.put(
        "capabilities",
        List.of(Map.of("type", "ui-extension", "config", Map.of("modules", List.of(module)))));
    refused("needs one of the groups [Access, Compute, Networking, Settings]");
    module.put("group", "Compute");
    assertEquals("Compute", parse().modules().getFirst().group());
    module.put("place", "tenant-tab");
    refused("has no group");
    module.remove("place");
    module.remove("group");
    refused("needs a place or targetKinds");
  }

  @Test
  void aCheckNamesItsKinds() {
    spec.put("capabilities", List.of(Map.of("type", "request-check", "optional", true)));
    refused("names no kinds");
    spec.put(
        "capabilities",
        List.of(
            Map.of(
                "type",
                "request-check",
                "optional",
                true,
                "config",
                Map.of("kinds", List.of("VM_CREATE")))));
    assertEquals(Set.of("VM_CREATE"), parse().checkedKinds());
    assertTrue(parse().capabilities().getFirst().optional());
  }
}
