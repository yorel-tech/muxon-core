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
package com.yorel.muxon.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The files that the Helm chart and the Compose install both have say the same. */
class HelmChartFilesTest {

  private static final Path ROOT = Path.of("..", "..");
  private static final Path CHART = ROOT.resolve("deploy/helm/muxon-core");
  private static final Pattern ROUTE =
      Pattern.compile("^\\s*(?:handle|@\\w+ path) (/.*?)( \\{)?$", Pattern.MULTILINE);

  @Test
  void theRealmIsTheOneOfTheComposeInstall() throws IOException {
    assertEquals(
        Files.readString(ROOT.resolve("compose/keycloak/realm-muxon-dev.json")),
        Files.readString(CHART.resolve("files/realm-muxon-dev.json")));
  }

  @Test
  void theGatewayHasTheRoutesOfTheComposeInstall() throws IOException {
    var compose = routes(ROOT.resolve("compose/gateway/Caddyfile"));
    // The web console forwards these in the Compose install.
    compose.add("/api/v1/*");
    assertEquals(compose, routes(CHART.resolve("files/Caddyfile")));
  }

  @Test
  void theImagesAreThoseOfTheComposeInstall() throws IOException {
    String compose = Files.readString(ROOT.resolve("compose/muxon.yml"));
    String values = Files.readString(CHART.resolve("values.yaml"));
    for (String image :
        List.of("postgres:18", "quay.io/keycloak/keycloak:26.4.0", "caddy:2-alpine")) {
      assertTrue(compose.contains(image) && values.contains("image: " + image), image);
    }
    for (String name :
        List.of("core-services", "orchestrator", "console-proxy", "web", "muxon-initializer")) {
      assertTrue(compose.contains("}/" + name + ":") && values.contains("image: " + name), name);
    }
  }

  private static TreeSet<String> routes(Path file) throws IOException {
    var routes = new TreeSet<String>();
    ROUTE
        .matcher(Files.readString(file))
        .results()
        .forEach(route -> routes.addAll(List.of(route.group(1).split(" "))));
    return routes;
  }
}
