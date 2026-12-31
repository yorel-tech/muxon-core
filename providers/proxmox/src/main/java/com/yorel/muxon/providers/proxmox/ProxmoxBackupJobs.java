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
package com.yorel.muxon.providers.proxmox;

import com.yorel.muxon.providers.backup.BackupJob;
import com.yorel.muxon.providers.backup.BackupProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/** Scheduled backup jobs of a Proxmox cluster ({@code /cluster/backup}). */
final class ProxmoxBackupJobs {

  private static final String JOBS = "/cluster/backup";

  /**
   * How long a VM waits for other backups on its node, in minutes. Proxmox gives up after 3 hours,
   * which is short when several jobs start at the same time.
   */
  private static final String LOCK_WAIT = "720";

  /**
   * Proxmox before 9.3 refuses a job whose notes name a variable that it does not know, so only the
   * oldest ones are used.
   */
  static final String NOTES = "{{guestname}} ({{vmid}})";

  /** Settings that would make a job do something else than its policy says. */
  private static final List<String> FOREIGN =
      List.of("all", "pool", "node", "exclude", "exclude-path", "script", "dow", "starttime");

  private final ProxmoxApiClient client;

  ProxmoxBackupJobs(ProxmoxApiClient client) {
    this.client = client;
  }

  List<BackupJob> list() {
    List<BackupJob> jobs = new ArrayList<>();
    for (JsonNode job : client.get(JOBS)) {
      if (!"lxc".equals(job.path("type").asString(""))) {
        jobs.add(read(job));
      }
    }
    return jobs;
  }

  private static BackupJob read(JsonNode job) {
    Map<String, Integer> retention = new TreeMap<>();
    options(job.path("prune-backups"))
        .forEach(
            (key, value) -> {
              if (key.startsWith("keep-") && value.matches("\\d+")) {
                retention.put(key.substring("keep-".length()), Integer.valueOf(value));
              }
            });
    Map<String, String> fleecing = options(job.path("fleecing"));
    return new BackupJob(
        job.path("id").asString(""),
        !"0".equals(text(job, "enabled")),
        schedule(job),
        text(job, "storage"),
        numbers(text(job, "vmid")),
        "1".equals(text(job, "all")),
        numbers(text(job, "exclude")),
        job.hasNonNull("pool") ? text(job, "pool") : null,
        retention,
        "1".equals(fleecing.get("enabled")) ? fleecing.get("storage") : null,
        text(job, "comment"),
        isStandard(job, retention.isEmpty()));
  }

  /** Jobs from before Proxmox 7.1 have days and a time instead of a schedule. */
  private static String schedule(JsonNode job) {
    return job.hasNonNull("schedule")
        ? text(job, "schedule")
        : (text(job, "dow") + " " + text(job, "starttime")).trim();
  }

  private static boolean isStandard(JsonNode job, boolean storageKeeps) {
    return "snapshot".equals(text(job, "mode"))
        && LOCK_WAIT.equals(text(job, "lockwait"))
        && "1".equals(text(job, "repeat-missed"))
        && NOTES.equals(text(job, "notes-template"))
        && "zstd".equals(text(job, "compress"))
        && (storageKeeps ? "0".equals(text(job, "remove")) : !"0".equals(text(job, "remove")))
        && FOREIGN.stream().allMatch(key -> text(job, key).isEmpty() || "0".equals(text(job, key)));
  }

  void save(BackupJob job) {
    requireMuxons(job.id());
    if (job.vmids().isEmpty() || job.all() || job.pool() != null) {
      throw new IllegalArgumentException("A backup job of Muxon names the VMs that it backs up");
    }
    JsonNode current = null;
    for (JsonNode row : client.get(JOBS)) {
      if (job.id().equals(row.path("id").asString(""))) {
        current = row;
      }
    }
    Map<String, String> settings = settings(job);
    if (current == null) {
      settings.put("id", job.id());
      client.postForm(JOBS, settings);
      return;
    }
    List<String> remove = new ArrayList<>();
    for (String key : FOREIGN) {
      if (current.hasNonNull(key)) {
        remove.add(key);
      }
    }
    for (String key : List.of("prune-backups", "fleecing")) {
      if (current.hasNonNull(key) && !settings.containsKey(key)) {
        remove.add(key);
      }
    }
    if (!remove.isEmpty()) {
      settings.put("delete", String.join(",", remove));
    }
    client.putForm(path(job.id()), settings);
  }

  private static Map<String, String> settings(BackupJob job) {
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("enabled", job.enabled() ? "1" : "0");
    settings.put("schedule", job.schedule());
    settings.put("storage", job.storage());
    settings.put(
        "vmid", job.vmids().stream().map(String::valueOf).collect(Collectors.joining(",")));
    settings.put("mode", "snapshot");
    // Without it Proxmox does not compress at all. A backup server ignores it.
    settings.put("compress", "zstd");
    settings.put("repeat-missed", "1");
    settings.put("lockwait", LOCK_WAIT);
    settings.put("notes-template", NOTES);
    settings.put("comment", job.comment());
    if (job.retention() == null) {
      settings.put("remove", "0");
    } else {
      settings.put("remove", "1");
      settings.put(
          "prune-backups",
          job.retention().entrySet().stream()
              .map(keep -> "keep-" + keep.getKey() + "=" + keep.getValue())
              .collect(Collectors.joining(",")));
    }
    if (job.fleecingStorage() != null) {
      settings.put("fleecing", "enabled=1,storage=" + job.fleecingStorage());
    }
    return settings;
  }

  void delete(String jobId) {
    requireMuxons(jobId);
    if (list().stream().anyMatch(job -> job.id().equals(jobId))) {
      client.delete(path(jobId));
    }
  }

  private static void requireMuxons(String jobId) {
    if (jobId == null || !jobId.startsWith(BackupProvider.JOB_PREFIX)) {
      throw new IllegalArgumentException("Muxon did not create the backup job " + jobId);
    }
  }

  private static String path(String jobId) {
    return JOBS + "/" + ProxmoxApiClient.encodeSegment(jobId);
  }

  /** Proxmox answers with a number, a string or a boolean, depending on the setting. */
  private static String text(JsonNode job, String key) {
    JsonNode value = job.path(key);
    return value.isBoolean() ? (value.asBoolean() ? "1" : "0") : value.asString("");
  }

  /** Proxmox gives these as an object, or as {@code key=value,key=value}. */
  private static Map<String, String> options(JsonNode value) {
    if (value.isObject()) {
      return value.propertyNames().stream()
          .collect(Collectors.toMap(key -> key, key -> text(value, key)));
    }
    return Arrays.stream(value.asString("").split(","))
        .map(part -> part.split("=", 2))
        .filter(pair -> pair.length == 2)
        .collect(Collectors.toMap(pair -> pair[0].trim(), pair -> pair[1].trim(), (a, b) -> b));
  }

  private static List<Integer> numbers(String list) {
    return Arrays.stream(list.split("[,;\\s]+"))
        .filter(number -> number.matches("\\d+"))
        .map(Integer::valueOf)
        .toList();
  }
}
