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

import com.yorel.muxon.db.claims.SingleCopy;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.InvalidManifestException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Carries out what the install kit wrote into {@code plugin_requests}. The kit cannot do it itself,
 * because only Core can talk to a plugin. It tries again until the plugin answers.
 */
@Component
public class PluginRequests {

  private static final Logger log = LoggerFactory.getLogger(PluginRequests.class);

  private final JdbcTemplate db;
  private final PluginService plugins;
  private final ObjectMapper json;

  public PluginRequests(JdbcTemplate db, PluginService plugins, ObjectMapper json) {
    this.db = db;
    this.plugins = plugins;
    this.json = json;
  }

  private record Request(
      String plugin, boolean enable, String manifest, Set<String> accepted, String error) {}

  @SingleCopy
  @Scheduled(
      fixedDelayString = "${muxon.plugins.requests.interval-seconds:10}",
      timeUnit = TimeUnit.SECONDS)
  public void carryOut() {
    List<Request> open =
        db.query(
            "SELECT plugin_name, enable, manifest, accepted, last_error FROM plugin_requests"
                + " WHERE NOT done ORDER BY plugin_name",
            (row, i) ->
                new Request(
                    row.getString("plugin_name"),
                    row.getBoolean("enable"),
                    row.getString("manifest"),
                    row.getArray("accepted") == null
                        ? null
                        : Arrays.stream((String[]) row.getArray("accepted").getArray())
                            .collect(Collectors.toSet()),
                    row.getString("last_error")));
    open.forEach(this::carryOut);
  }

  private void carryOut(Request request) {
    String error = null;
    try {
      if (request.enable()) {
        enable(request);
      } else {
        plugins.disableAll(request.plugin());
      }
    } catch (PluginRegistrationException | InvalidManifestException e) {
      error = e.getMessage();
      if (!error.equals(request.error())) {
        log.warn("The plugin {} of the kit is not active yet: {}", request.plugin(), error);
      }
    }
    // Only this request, because the kit may have written a new one in the meantime.
    db.update(
        "UPDATE plugin_requests SET done = ?, last_error = ?, updated_at = now()"
            + " WHERE plugin_name = ? AND enable = ? AND manifest IS NOT DISTINCT FROM ?::jsonb",
        error == null,
        error,
        request.plugin(),
        request.enable(),
        request.manifest());
  }

  private void enable(Request request) {
    Map<String, Object> source =
        json.readValue(request.manifest(), new TypeReference<Map<String, Object>>() {});
    PluginManifest manifest = PluginManifest.parse(source);
    if (!manifest.name().equals(request.plugin())) {
      throw new PluginRegistrationException(
          "The manifest is for the plugin %s, not %s".formatted(manifest.name(), request.plugin()));
    }
    plugins.activateFromKit(source, request.accepted());
  }
}
