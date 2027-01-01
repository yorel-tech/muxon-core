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
package com.yorel.muxon.services.alerts;

import com.yorel.muxon.services.instances.PlatformInstancesService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Finds what is wrong from what Core already knows: the statuses and usage that the connection
 * tests and the usage refresher store, and the outcome of jobs. It calls no hypervisor.
 */
@Component
public class AlertConditions {

  private static final int MAX_ERROR_LENGTH = 300;

  /** Muxon itself, as the resource of an alert. */
  static final UUID PLATFORM = new UUID(0, 0);

  private final JdbcTemplate db;
  private final PlatformInstancesService instances;
  private final Duration unreachableAfter;
  private final Duration jobFailureLifetime;
  private final Thresholds memory;
  private final Thresholds storage;
  private final Duration redundancyLostAfter;

  record Thresholds(double warning, double critical) {

    AlertSeverity severity(double usedPercent) {
      if (usedPercent >= critical) {
        return AlertSeverity.CRITICAL;
      }
      return usedPercent >= warning ? AlertSeverity.WARNING : null;
    }
  }

  public AlertConditions(
      JdbcTemplate db,
      PlatformInstancesService instances,
      @Value("${muxon.alerts.provider-unreachable-after:5m}") Duration unreachableAfter,
      @Value("${muxon.alerts.job-failure-lifetime:24h}") Duration jobFailureLifetime,
      @Value("${muxon.alerts.memory-warning-percent:90}") double memoryWarning,
      @Value("${muxon.alerts.memory-critical-percent:95}") double memoryCritical,
      @Value("${muxon.alerts.storage-warning-percent:85}") double storageWarning,
      @Value("${muxon.alerts.storage-critical-percent:95}") double storageCritical,
      @Value("${muxon.alerts.redundancy-lost-after:2m}") Duration redundancyLostAfter) {
    this.db = db;
    this.instances = instances;
    this.redundancyLostAfter = redundancyLostAfter;
    this.unreachableAfter = unreachableAfter;
    this.jobFailureLifetime = jobFailureLifetime;
    this.memory = new Thresholds(memoryWarning, memoryCritical);
    this.storage = new Thresholds(storageWarning, storageCritical);
  }

  private List<AlertConditionSource> sources = List.of();

  @Autowired(required = false)
  void setSources(List<AlertConditionSource> sources) {
    this.sources = sources;
  }

  public List<AlertCondition> current(Instant now) {
    List<AlertCondition> found = new ArrayList<>();
    providerErrors(found);
    unreachableProviders(found, now);
    downNodes(found);
    fullClusters(found);
    brokenVms(found);
    failedJobs(found, now);
    sources.forEach(source -> found.addAll(source.current(now)));
    missingCopies(found);
    return found;
  }

  private void providerErrors(List<AlertCondition> found) {
    db.query(
        "SELECT id, name, status FROM providers WHERE status IN ('ERROR', 'DISCONNECTED')",
        row -> {
          String name = row.getString("name");
          found.add(
              AlertCondition.of(
                  AlertRule.PROVIDER_ERROR,
                  AlertSeverity.CRITICAL,
                  "PROVIDER",
                  row.getObject("id", UUID.class),
                  name,
                  "Provider %s is in status %s".formatted(name, row.getString("status"))));
        });
  }

  /** A provider that stops answering keeps its stored status; only the node readings age. */
  private void unreachableProviders(List<AlertCondition> found, Instant now) {
    db.query(
        "SELECT p.id, p.name, max(n.last_seen_at) AS seen FROM providers p"
            + " JOIN nodes n ON n.provider_id = p.id"
            + " WHERE p.status NOT IN ('ERROR', 'DISCONNECTED')"
            + " AND n.status <> 'DOWN' AND n.status <> 'MAINTENANCE'"
            + " GROUP BY p.id, p.name HAVING max(n.last_seen_at) < ?",
        row -> {
          String name = row.getString("name");
          found.add(
              AlertCondition.of(
                  AlertRule.PROVIDER_UNREACHABLE,
                  AlertSeverity.CRITICAL,
                  "PROVIDER",
                  row.getObject("id", UUID.class),
                  name,
                  "Provider %s has not answered since %s"
                      .formatted(name, row.getTimestamp("seen").toInstant())));
        },
        Timestamp.from(now.minus(unreachableAfter)));
  }

  private void downNodes(List<AlertCondition> found) {
    db.query(
        "SELECT n.id, n.name, p.name AS provider FROM nodes n"
            + " JOIN providers p ON p.id = n.provider_id WHERE n.status = 'DOWN'",
        row -> {
          String name = row.getString("name");
          found.add(
              AlertCondition.of(
                  AlertRule.NODE_DOWN,
                  AlertSeverity.CRITICAL,
                  "NODE",
                  row.getObject("id", UUID.class),
                  name,
                  "Node %s of provider %s is down".formatted(name, row.getString("provider"))));
        });
  }

  private void fullClusters(List<AlertCondition> found) {
    db.query(
        "SELECT c.id, c.name, p.name AS provider,"
            + " (c.resources->'memory'->>'totalMb')::float8 AS memory_total,"
            + " (c.resources->'memory'->>'availableMb')::float8 AS memory_free,"
            + " (c.resources->'storage'->>'totalGb')::float8 AS storage_total,"
            + " (c.resources->'storage'->>'availableGb')::float8 AS storage_free"
            + " FROM node_clusters c JOIN providers p ON p.id = c.provider_id",
        row -> {
          UUID id = row.getObject("id", UUID.class);
          String name = row.getString("name");
          String where = name + " of provider " + row.getString("provider");
          fullness(
              found,
              AlertRule.CLUSTER_MEMORY_HIGH,
              memory,
              id,
              name,
              "Memory of cluster " + where,
              row.getObject("memory_total", Double.class),
              row.getObject("memory_free", Double.class));
          fullness(
              found,
              AlertRule.CLUSTER_STORAGE_HIGH,
              storage,
              id,
              name,
              "Storage of cluster " + where,
              row.getObject("storage_total", Double.class),
              row.getObject("storage_free", Double.class));
        });
  }

  private static void fullness(
      List<AlertCondition> found,
      AlertRule rule,
      Thresholds thresholds,
      UUID id,
      String name,
      String what,
      Double total,
      Double free) {
    if (total == null || free == null || total <= 0) {
      return;
    }
    double used = 100.0 * (total - free) / total;
    AlertSeverity severity = thresholds.severity(used);
    if (severity != null) {
      found.add(
          AlertCondition.of(
              rule,
              severity,
              "CLUSTER",
              id,
              name,
              "%s is %d%% used".formatted(what, (int) Math.floor(used))));
    }
  }

  private void brokenVms(List<AlertCondition> found) {
    db.query(
        "SELECT id, name FROM vms WHERE status = 'ERROR'",
        row -> {
          String name = row.getString("name");
          found.add(
              AlertCondition.of(
                  AlertRule.VM_ERROR,
                  AlertSeverity.WARNING,
                  "VM",
                  row.getObject("id", UUID.class),
                  name,
                  "VM %s is in status ERROR".formatted(name)));
        });
  }

  /** The newest finished run of each job on each resource, when it failed recently. */
  private void failedJobs(List<AlertCondition> found, Instant now) {
    db.query(
        "SELECT j.job_type, j.target_entity_type, j.target_entity_id, j.error_message,"
            + " COALESCE(v.name, p.name, l.name) AS name"
            + " FROM (SELECT DISTINCT ON (job_type, target_entity_id) * FROM jobs"
            + "   WHERE status IN ('COMPLETED', 'FAILED')"
            + "   ORDER BY job_type, target_entity_id, created_at DESC) j"
            + " LEFT JOIN vms v ON v.id = j.target_entity_id"
            + " LEFT JOIN providers p ON p.id = j.target_entity_id"
            + " LEFT JOIN content_libraries l ON l.id = j.target_entity_id"
            + " WHERE j.status = 'FAILED' AND COALESCE(j.completed_at, j.created_at) > ?",
        row -> {
          String job = row.getString("job_type");
          String type = row.getString("target_entity_type");
          UUID target = row.getObject("target_entity_id", UUID.class);
          String name = row.getString("name");
          if (name == null) {
            name = target.toString();
          }
          String error = row.getString("error_message");
          String message = "Job %s failed for %s".formatted(job, name);
          if (error != null && !error.isBlank()) {
            message +=
                ": "
                    + (error.length() > MAX_ERROR_LENGTH
                        ? error.substring(0, MAX_ERROR_LENGTH) + "..."
                        : error);
          }
          found.add(
              new AlertCondition(
                  AlertRule.JOB_FAILED,
                  AlertSeverity.WARNING,
                  type,
                  target,
                  name,
                  message,
                  AlertRule.JOB_FAILED + ":" + job + ":" + target));
        },
        Timestamp.from(now.minus(jobFailureLifetime)));
  }

  /** One alert for all missing copies, because they usually have the same cause: a lost server. */
  private void missingCopies(List<AlertCondition> found) {
    List<String> missing = instances.missingFor(redundancyLostAfter);
    if (!missing.isEmpty()) {
      found.add(
          AlertCondition.of(
              AlertRule.REDUNDANCY_LOST,
              AlertSeverity.CRITICAL,
              "PLATFORM",
              PLATFORM,
              "Muxon",
              "Muxon may not survive the loss of another server. Copies running: "
                  + String.join("; ", missing)));
    }
  }
}
