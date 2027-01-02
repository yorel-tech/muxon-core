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

import com.yorel.muxon.services.alerts.AlertCondition;
import com.yorel.muxon.services.alerts.AlertConditionSource;
import com.yorel.muxon.services.alerts.AlertRule;
import com.yorel.muxon.services.alerts.AlertSeverity;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Finds plugins that are down, or that will not be able to connect soon. */
@Component
class PluginAlerts implements AlertConditionSource {

  private static final Duration BEFORE_END = Duration.ofDays(14);

  private final JdbcTemplate db;

  PluginAlerts(JdbcTemplate db) {
    this.db = db;
  }

  private record Row(UUID id, String name, boolean down, String error, Instant ends) {}

  @Override
  public List<AlertCondition> current(Instant now) {
    List<Row> rows =
        db.query(
            // A plugin that checks requests has an alert of its own, which is more serious.
            "SELECT p.id, p.name, p.last_error, c.newest_ends_at,"
                + " p.status = 'DEGRADED' AND NOT EXISTS (SELECT 1 FROM plugin_capabilities a"
                + " WHERE a.plugin_id = p.id AND a.accepted"
                + " AND a.capability_type = 'REQUEST_CHECK') AS down"
                + " FROM plugins p LEFT JOIN plugin_certificates c ON c.plugin_name = p.name"
                + " WHERE p.source = 'EXTERNAL' AND p.status IN ('ACTIVE', 'DEGRADED')",
            (row, i) ->
                new Row(
                    row.getObject("id", UUID.class),
                    row.getString("name"),
                    row.getBoolean("down"),
                    row.getString("last_error"),
                    row.getTimestamp("newest_ends_at") == null
                        ? null
                        : row.getTimestamp("newest_ends_at").toInstant()));
    List<AlertCondition> found = new ArrayList<>();
    for (Row row : rows) {
      if (row.down()) {
        found.add(
            condition(
                AlertRule.PLUGIN_DOWN,
                row,
                "The plugin %s does not work%s"
                    .formatted(row.name(), row.error() == null ? "" : ". " + row.error())));
      }
      if (row.ends() != null && row.ends().isBefore(now.plus(BEFORE_END))) {
        found.add(
            condition(
                AlertRule.PLUGIN_CERTIFICATE_ENDS,
                row,
                "The certificate of the plugin %s ends on %s and was not renewed"
                    .formatted(row.name(), row.ends().atZone(ZoneOffset.UTC).toLocalDate())));
      }
    }
    return found;
  }

  private static AlertCondition condition(AlertRule rule, Row row, String message) {
    return AlertCondition.of(rule, AlertSeverity.WARNING, "PLUGIN", row.id(), row.name(), message);
  }
}
