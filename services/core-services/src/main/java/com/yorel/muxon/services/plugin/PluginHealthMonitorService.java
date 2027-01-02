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

import com.yorel.muxon.api.enums.PluginSource;
import com.yorel.muxon.api.enums.PluginStatus;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.claims.SingleCopy;
import com.yorel.muxon.db.model.PluginEntity;
import com.yorel.muxon.db.repository.PluginRepository;
import com.yorel.muxon.plugins.PluginUnavailableException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Asks the active plugins whether they work. After three failures in a row a plugin is {@code
 * DEGRADED}, and after one good answer it is {@code ACTIVE} again. Nothing else changes this state.
 */
@Service
public class PluginHealthMonitorService {

  private static final Logger log = LoggerFactory.getLogger(PluginHealthMonitorService.class);
  private static final int FAILURES_FOR_DEGRADED = 3;

  private final PluginRepository plugins;
  private final PluginInspector inspector;
  private final CacheChanges cacheChanges;
  private final JdbcTemplate db;
  private final TransactionTemplate transaction;

  public PluginHealthMonitorService(
      PluginRepository plugins,
      PluginInspector inspector,
      CacheChanges cacheChanges,
      JdbcTemplate db,
      PlatformTransactionManager transactions) {
    this.plugins = plugins;
    this.inspector = inspector;
    this.cacheChanges = cacheChanges;
    this.db = db;
    this.transaction = new TransactionTemplate(transactions);
  }

  @SingleCopy
  @Scheduled(
      fixedDelayString = "${muxon.plugins.health.interval-seconds:30}",
      timeUnit = TimeUnit.SECONDS)
  public void pollAll() {
    for (PluginStatus status : List.of(PluginStatus.ACTIVE, PluginStatus.DEGRADED)) {
      plugins.findByStatus(status).stream()
          .filter(plugin -> plugin.getSource() != PluginSource.BUILTIN)
          .forEach(this::check);
    }
  }

  /** Results are kept for a week, and sent emails for as long as a plugin may repeat them. */
  @SingleCopy
  @Scheduled(fixedDelay = 6, initialDelay = 1, timeUnit = TimeUnit.HOURS)
  public void removeOld() {
    db.update("DELETE FROM plugin_health_log WHERE checked_at < now() - interval '7 days'");
    db.update("DELETE FROM plugin_emails WHERE created_at < now() - interval '60 days'");
  }

  public Map<String, Object> checkNow(UUID id) {
    PluginEntity plugin =
        plugins
            .findById(id)
            .orElseThrow(() -> new PluginNotFoundException("Plugin not found: " + id));
    if (plugin.getSource() == PluginSource.BUILTIN) {
      return Map.of("healthy", true, "statusMessage", "builtin plugin", "latencyMs", 0);
    }
    return check(plugin);
  }

  private Map<String, Object> check(PluginEntity plugin) {
    long start = System.nanoTime();
    String error = null;
    try {
      // No transaction is open while the plugin is asked.
      inspector.checkHealth(PluginService.target(plugin));
    } catch (PluginUnavailableException e) {
      error = e.getMessage();
    }
    int latency = (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    String problem = error;
    transaction.executeWithoutResult(status -> save(plugin, problem, latency));
    Map<String, Object> result = new HashMap<>();
    result.put("healthy", error == null);
    result.put("statusMessage", error == null ? "ok" : error);
    result.put("latencyMs", latency);
    return result;
  }

  private void save(PluginEntity plugin, String error, int latency) {
    UUID id = plugin.getId();
    int kept =
        db.update(
            "INSERT INTO plugin_health_log (plugin_id, success, error_detail, latency_ms)"
                + " SELECT id, ?, ?, ? FROM plugins WHERE id = ?",
            error == null,
            error,
            latency,
            id);
    if (kept == 0) {
      return;
    }
    // By its current state, because an administrator may have disabled it in the meantime.
    int changed;
    if (error == null) {
      changed =
          db.update(
              "UPDATE plugins SET status = 'ACTIVE', last_error = NULL"
                  + " WHERE id = ? AND status = 'DEGRADED'",
              id);
    } else {
      changed =
          db.update(
              "UPDATE plugins SET status = 'DEGRADED', last_error = ?"
                  + " WHERE id = ? AND status = 'ACTIVE' AND 0 = (SELECT count(*) FILTER (WHERE"
                  + " success) + GREATEST(0, ? - count(*)) FROM (SELECT success FROM"
                  + " plugin_health_log WHERE plugin_id = ? ORDER BY checked_at DESC LIMIT ?) l)",
              error,
              id,
              FAILURES_FOR_DEGRADED,
              id,
              FAILURES_FOR_DEGRADED);
    }
    if (changed > 0) {
      cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.STATE);
      log.warn(
          "Plugin {} {} {}",
          plugin.getName(),
          plugin.getVersion(),
          error == null ? "works again" : "is degraded: " + error);
    }
  }
}
