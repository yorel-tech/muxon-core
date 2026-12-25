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
package com.yorel.muxon.services.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Publishes what the database knows about the platform as Prometheus gauges. */
@Component
public class PlatformMetrics {

  private static final long MIB = 1024L * 1024L;

  private final JdbcTemplate db;

  private final MultiGauge providers;
  private final MultiGauge nodes;
  private final MultiGauge vms;
  private final MultiGauge jobs;
  private final MultiGauge openAlerts;
  private final MultiGauge cpuCores;
  private final MultiGauge cpuUsed;
  private final MultiGauge memoryTotal;
  private final MultiGauge memoryAvailable;
  private final MultiGauge storageTotal;
  private final MultiGauge storageAvailable;

  public PlatformMetrics(JdbcTemplate db, MeterRegistry registry) {
    this.db = db;
    providers = gauge(registry, "muxon.providers", "Providers by status");
    nodes = gauge(registry, "muxon.nodes", "Nodes by status");
    vms = gauge(registry, "muxon.vms", "VMs by status");
    jobs = gauge(registry, "muxon.jobs", "Jobs by status");
    openAlerts = gauge(registry, "muxon.alerts.open", "Open alerts by severity");
    cpuCores = gauge(registry, "muxon.cluster.cpu.cores", "CPUs of the online nodes");
    cpuUsed = gauge(registry, "muxon.cluster.cpu.used.ratio", "Share of CPU in use, 0-1");
    memoryTotal = gauge(registry, "muxon.cluster.memory.total.bytes", "Memory");
    memoryAvailable = gauge(registry, "muxon.cluster.memory.available.bytes", "Free memory");
    storageTotal = gauge(registry, "muxon.cluster.storage.total.bytes", "Storage");
    storageAvailable = gauge(registry, "muxon.cluster.storage.available.bytes", "Free storage");
  }

  private static MultiGauge gauge(MeterRegistry registry, String name, String description) {
    return MultiGauge.builder(name).description(description).register(registry);
  }

  @Scheduled(
      initialDelayString = "${muxon.metrics.initial-delay-ms:5000}",
      fixedDelayString = "${muxon.metrics.refresh-interval-ms:30000}")
  public void refresh() {
    count(providers, "SELECT status, count(*) FROM providers GROUP BY 1", "status");
    count(nodes, "SELECT status::text, count(*) FROM nodes GROUP BY 1", "status");
    count(vms, "SELECT status::text, count(*) FROM vms GROUP BY 1", "status");
    count(jobs, "SELECT status::text, count(*) FROM jobs GROUP BY 1", "status");
    count(
        openAlerts,
        "SELECT severity, count(*) FROM alerts WHERE resolved_at IS NULL GROUP BY 1",
        "severity");
    clusters();
  }

  private void count(MultiGauge gauge, String sql, String tag) {
    List<MultiGauge.Row<?>> rows =
        new ArrayList<>(
            db.query(
                sql,
                (row, i) -> MultiGauge.Row.of(Tags.of(tag, row.getString(1)), row.getLong(2))));
    gauge.register(rows, true);
  }

  private void clusters() {
    List<MultiGauge.Row<?>> cores = new ArrayList<>();
    List<MultiGauge.Row<?>> used = new ArrayList<>();
    List<MultiGauge.Row<?>> memory = new ArrayList<>();
    List<MultiGauge.Row<?>> memoryFree = new ArrayList<>();
    List<MultiGauge.Row<?>> storage = new ArrayList<>();
    List<MultiGauge.Row<?>> storageFree = new ArrayList<>();
    db.query(
        "SELECT c.id::text AS id, c.name, p.name AS provider,"
            + " (c.resources->'cpu'->>'total')::float8 AS cores,"
            + " (c.resources->'cpu'->>'usedPercent')::float8 / 100 AS cpu_used,"
            + " (c.resources->'memory'->>'totalMb')::float8 AS memory,"
            + " (c.resources->'memory'->>'availableMb')::float8 AS memory_free,"
            + " (c.resources->'storage'->>'totalGb')::float8 AS storage,"
            + " (c.resources->'storage'->>'availableGb')::float8 AS storage_free"
            + " FROM node_clusters c JOIN providers p ON p.id = c.provider_id",
        row -> {
          Tags tags =
              Tags.of(
                  "cluster_id", row.getString("id"),
                  "cluster", row.getString("name"),
                  "provider", row.getString("provider"));
          add(cores, tags, row.getObject("cores", Double.class), 1);
          add(used, tags, row.getObject("cpu_used", Double.class), 1);
          add(memory, tags, row.getObject("memory", Double.class), MIB);
          add(memoryFree, tags, row.getObject("memory_free", Double.class), MIB);
          add(storage, tags, row.getObject("storage", Double.class), 1024 * MIB);
          add(storageFree, tags, row.getObject("storage_free", Double.class), 1024 * MIB);
        });
    cpuCores.register(cores, true);
    cpuUsed.register(used, true);
    memoryTotal.register(memory, true);
    memoryAvailable.register(memoryFree, true);
    storageTotal.register(storage, true);
    storageAvailable.register(storageFree, true);
  }

  private static void add(List<MultiGauge.Row<?>> rows, Tags tags, Double value, long unit) {
    if (value != null) {
      rows.add(MultiGauge.Row.of(tags, value * unit));
    }
  }
}
