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

import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.Route;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/** Finds the route of a plugin for a request. */
@Component
public class PluginRoutes {

  public static final String SYSTEM = "/api/v1/plugins/{plugin}/**";
  public static final String TENANT = "/api/v1/tenants/{tenantId}/plugins/{plugin}/**";

  private static final Pattern PATH =
      Pattern.compile("/api/v1/(?:tenants/([^/]+)/)?plugins/([^/]+)/(.+)");
  private static final String FOUND = PluginRoutes.class.getName() + ".found";

  private final ActivePlugins plugins;

  public PluginRoutes(ActivePlugins plugins) {
    this.plugins = plugins;
  }

  /**
   * @param tenantId null for the system scope
   */
  public record Match(
      ActivePlugin plugin, Route route, Map<String, String> pathValues, UUID tenantId) {}

  /**
   * The same answer for every call within a request, so that the route whose permission was checked
   * is the one that the plugin gets.
   */
  @SuppressWarnings("unchecked")
  public Optional<Match> find(HttpServletRequest request) {
    Object known = request.getAttribute(FOUND);
    if (known == null) {
      known = search(request.getMethod(), request.getRequestURI());
      request.setAttribute(FOUND, known);
    }
    return (Optional<Match>) known;
  }

  Optional<Match> search(String method, String uri) {
    Matcher path = PATH.matcher(uri);
    if (!path.matches()) {
      return Optional.empty();
    }
    UUID tenantId = null;
    if (path.group(1) != null) {
      tenantId = id(path.group(1));
      if (tenantId == null) {
        return Optional.empty();
      }
    }
    List<String> segments =
        Arrays.stream(path.group(3).split("/", -1))
            .map(s -> UriUtils.decode(s, StandardCharsets.UTF_8))
            .toList();
    if (segments.stream().anyMatch(String::isEmpty)) {
      return Optional.empty();
    }
    ActivePlugin plugin =
        plugins.find(path.group(2)).filter(p -> p.has(PluginManifest.API)).orElse(null);
    if (plugin == null) {
      return Optional.empty();
    }
    for (Route route : plugin.manifest().routes()) {
      if (route.method().equals(method) && route.tenantScope() == (tenantId != null)) {
        Optional<Map<String, String>> values = route.match(segments);
        if (values.isPresent()) {
          return Optional.of(new Match(plugin, route, values.get(), tenantId));
        }
      }
    }
    return Optional.empty();
  }

  /** Only the usual form, because other code compares the ID as text. */
  private static UUID id(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equalsIgnoreCase(text) ? id : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
