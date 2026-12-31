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

import com.yorel.muxon.providers.backup.Backup;
import com.yorel.muxon.providers.backup.BackupContents;
import com.yorel.muxon.providers.backup.BackupFailure;
import com.yorel.muxon.providers.backup.BackupGuest;
import com.yorel.muxon.providers.backup.BackupJob;
import com.yorel.muxon.providers.backup.BackupNode;
import com.yorel.muxon.providers.backup.BackupProvider;
import com.yorel.muxon.providers.backup.BackupRequest;
import com.yorel.muxon.providers.backup.BackupStorage;
import com.yorel.muxon.providers.backup.NewVmRestore;
import com.yorel.muxon.providers.backup.RestoredVm;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Task;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Backups of the VMs of a Proxmox cluster, on its own storages or a Proxmox Backup Server. */
public final class ProxmoxBackups implements BackupProvider {

  /** A large VM over a slow line can take this long. */
  private static final Duration TRANSFER_TIMEOUT = Duration.ofHours(48);

  private static final Duration DELETE_TIMEOUT = Duration.ofMinutes(30);
  private static final int FAILED_TASKS = 100;
  private static final int MAX_REASON = 500;

  private static final Pattern VM_FAILED =
      Pattern.compile("ERROR: Backup of VM (\\d+) failed - (.*)");
  private static final Pattern SETTING = Pattern.compile("([a-z][a-z_]*\\d*):\\s*(.*)");
  private static final Pattern DISK = Pattern.compile("(scsi|virtio|sata|ide)\\d+");

  private record Right(String privilege, String path) {}

  private final ProxmoxApiClient client;
  private final ProxmoxBackupJobs jobs;
  private final ProxmoxTrackedTasks tasks;
  private final ProxmoxRestore restore;
  private final Map<String, String> nodesOfStorages = new HashMap<>();
  private List<String> onlineNodes;

  ProxmoxBackups(ProxmoxApiClient client, String cluster, ProxmoxTaskPoller.Sleeper sleeper) {
    this.client = client;
    this.jobs = new ProxmoxBackupJobs(client);
    this.tasks = new ProxmoxTrackedTasks(client, sleeper);
    this.restore = new ProxmoxRestore(client, cluster, tasks, TRANSFER_TIMEOUT);
  }

  /** What it learns about the cluster is kept, so an instance is for one piece of work. */
  public static ProxmoxBackups connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxBackups(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)),
        endpoint,
        duration -> Thread.sleep(duration.toMillis()));
  }

  // Cluster

  @Override
  public List<BackupNode> nodes() {
    List<BackupNode> nodes = new ArrayList<>();
    for (JsonNode row : client.get("/nodes")) {
      String name = row.path("node").asString("");
      boolean online = "online".equals(row.path("status").asString(""));
      nodes.add(new BackupNode(name, online, online ? zone(name) : null));
    }
    nodes.sort(Comparator.comparing(BackupNode::name));
    return nodes.stream().map(node -> withNamedZone(node, nodes)).toList();
  }

  /**
   * A node that does not name its zone has only an offset. When the clock of another node has the
   * same offset, they are in one zone, which must not look like two.
   */
  private static BackupNode withNamedZone(BackupNode node, List<BackupNode> all) {
    if (!(node.zone() instanceof ZoneOffset offset)) {
      return node;
    }
    Instant now = Instant.now();
    return all.stream()
        .map(BackupNode::zone)
        .filter(zone -> zone != null && !(zone instanceof ZoneOffset))
        .filter(zone -> zone.getRules().getOffset(now).equals(offset))
        .findFirst()
        .map(zone -> new BackupNode(node.name(), node.online(), zone))
        .orElse(node);
  }

  /** Some nodes do not name their zone. Their two clocks then tell the offset. */
  private ZoneId zone(String node) {
    JsonNode time = client.get(ProxmoxTrackedTasks.nodePath(node) + "/time");
    try {
      if (time.hasNonNull("timezone")) {
        return ZoneId.of(time.path("timezone").asString(""));
      }
    } catch (DateTimeException e) {
      // Java does not know the name.
    }
    return time.hasNonNull("localtime") && time.hasNonNull("time")
        ? ZoneOffset.ofTotalSeconds(
            Math.toIntExact(time.path("localtime").asLong() - time.path("time").asLong()))
        : null;
  }

  private List<String> onlineNodes() {
    if (onlineNodes == null) {
      List<String> online = new ArrayList<>();
      for (JsonNode row : client.get("/nodes")) {
        if ("online".equals(row.path("status").asString(""))) {
          online.add(row.path("node").asString(""));
        }
      }
      online.sort(Comparator.naturalOrder());
      onlineNodes = online;
    }
    return onlineNodes;
  }

  @Override
  public List<BackupStorage> storages() {
    Map<String, JsonNode> usage = new HashMap<>();
    Map<String, List<String>> usableOn = new HashMap<>();
    for (String node : onlineNodes()) {
      for (JsonNode row :
          client.get(ProxmoxTrackedTasks.nodePath(node) + "/storage?content=backup")) {
        if (row.path("active").asInt(0) == 1) {
          String name = row.path("storage").asString("");
          usage.putIfAbsent(name, row);
          usableOn.computeIfAbsent(name, key -> new ArrayList<>()).add(node);
        }
      }
    }
    List<BackupStorage> storages = new ArrayList<>();
    for (JsonNode storage : client.get("/storage")) {
      if (!Arrays.asList(storage.path("content").asString("").split(",")).contains("backup")
          || storage.path("disable").asInt(0) == 1) {
        continue;
      }
      String name = storage.path("storage").asString("");
      String location = location(storage);
      List<String> usable = usableOn.getOrDefault(name, List.of());
      JsonNode sizes = usage.get(name);
      storages.add(
          new BackupStorage(
              name,
              storage.path("type").asString(""),
              location,
              location != null
                  || storage.path("shared").asInt(0) == 1
                  || (sizes != null && sizes.path("shared").asInt(0) == 1),
              onlineNodes().stream().filter(node -> !usable.contains(node)).toList(),
              size(sizes, "total"),
              size(sizes, "avail")));
    }
    storages.sort(Comparator.comparing(BackupStorage::name));
    return storages;
  }

  private static Long size(JsonNode storage, String key) {
    return storage == null || !storage.hasNonNull(key) ? null : storage.path(key).asLong();
  }

  private static String location(JsonNode storage) {
    List<String> parts =
        switch (storage.path("type").asString("")) {
          case "pbs" -> List.of("server", "datastore", "namespace");
          case "nfs" -> List.of("server", "export", "subdir");
          case "cifs" -> List.of("server", "share", "subdir");
          case "cephfs" -> List.of("monhost", "fs-name", "subdir");
          default -> List.of();
        };
    if (parts.isEmpty()) {
      return null;
    }
    StringBuilder location = new StringBuilder(storage.path("type").asString(""));
    parts.forEach(part -> location.append('|').append(storage.path(part).asString("")));
    return location.toString();
  }

  @Override
  public List<String> missingRights(String storage) {
    JsonNode granted = client.get("/access/permissions");
    String path = "/storage/" + storage;
    return List.of(
            new Right("Sys.Modify", "/"),
            new Right("VM.Backup", "/vms"),
            new Right("Datastore.Allocate", path),
            new Right("Datastore.AllocateSpace", path))
        .stream()
        .filter(right -> !has(granted, right.privilege(), right.path()))
        .map(right -> right.privilege() + " on " + right.path())
        .toList();
  }

  /**
   * Proxmox lists the paths that have rights of their own. For others, those of the closest path
   * above count if they are handed down, which the value 1 says.
   */
  static boolean has(JsonNode granted, String privilege, String wantedPath) {
    String path = wantedPath;
    boolean exact = true;
    while (true) {
      if (granted.has(path)) {
        JsonNode value = granted.path(path).path(privilege);
        return exact ? !value.isMissingNode() : value.asInt(0) == 1;
      }
      if ("/".equals(path)) {
        return false;
      }
      path = path.lastIndexOf('/') <= 0 ? "/" : path.substring(0, path.lastIndexOf('/'));
      exact = false;
    }
  }

  @Override
  public List<BackupGuest> guests() {
    List<BackupGuest> guests = new ArrayList<>();
    for (JsonNode row : client.get("/cluster/resources?type=vm")) {
      if ("qemu".equals(row.path("type").asString(""))) {
        guests.add(
            new BackupGuest(
                row.path("vmid").asInt(),
                row.path("node").asString(""),
                row.hasNonNull("pool") ? row.path("pool").asString("") : null));
      }
    }
    return guests;
  }

  @Override
  public Optional<String> guestIdentity(int vmid) {
    return ProxmoxVmLocator.find(client, vmid)
        .map(node -> client.get(ProxmoxTrackedTasks.nodePath(node) + "/qemu/" + vmid + "/config"))
        .map(ProxmoxBackups::identity);
  }

  /** Since 9.3, {@code meta} has a {@code uid} that no other guest has. */
  private static String identity(JsonNode config) {
    return Arrays.stream(config.path("meta").asString("").split(","))
        .filter(part -> part.startsWith("uid="))
        .map(part -> part.substring("uid=".length()))
        .findFirst()
        .orElse(null);
  }

  // Jobs

  @Override
  public List<BackupJob> jobs() {
    return jobs.list();
  }

  @Override
  public void saveJob(BackupJob job) {
    jobs.save(job);
  }

  @Override
  public void deleteJob(String jobId) {
    jobs.delete(jobId);
  }

  // Backups

  @Override
  public List<Backup> backups(String storage) {
    return backups(storage, null);
  }

  private List<Backup> backups(String storage, Integer vmid) {
    List<Backup> backups = new ArrayList<>();
    for (JsonNode row :
        client.get(
            contentPath(storage) + "?content=backup" + (vmid == null ? "" : "&vmid=" + vmid))) {
      String volume = row.path("volid").asString("");
      if (volume.contains("vzdump-lxc-") || volume.contains(":backup/ct/")) {
        continue;
      }
      JsonNode verification = row.path("verification").path("state");
      backups.add(
          new Backup(
              volume,
              row.path("vmid").asInt(),
              Instant.ofEpochSecond(row.path("ctime").asLong(0)),
              row.path("size").asLong(0),
              row.path("protected").asInt(0) == 1,
              verification.isMissingNode() ? null : "ok".equals(verification.asString("")),
              row.hasNonNull("encrypted") && !"0".equals(row.path("encrypted").asString("")),
              row.path("notes").asString("")));
    }
    return backups;
  }

  @Override
  public BackupContents contents(String volume) {
    String text =
        client
            .get(
                ProxmoxTrackedTasks.nodePath(nodeWith(storageOf(volume)))
                    + "/vzdump/extractconfig?volume="
                    + ProxmoxApiClient.encodeSegment(volume))
            .asString("");
    ObjectNode config = JsonNodeFactory.instance.objectNode();
    int excluded = 0;
    for (String line : text.split("\\R")) {
      if (line.startsWith("[")) {
        break; // the settings of snapshots
      }
      Matcher setting = SETTING.matcher(line);
      if (!setting.matches()) {
        continue;
      }
      String value = setting.group(2);
      if (DISK.matcher(setting.group(1)).matches()
          && Arrays.asList(value.split(",")).contains("backup=0")) {
        excluded++;
        continue;
      }
      config.put(setting.group(1), value);
    }
    if (config.isEmpty()) {
      throw new IllegalStateException("The backup holds no settings of a VM");
    }
    return new BackupContents(
        config.path("name").asString(""),
        config.path("sockets").asInt(1) * config.path("cores").asInt(1),
        ProxmoxVmInventory.memoryMb(config),
        ProxmoxVmInventory.disks(config).stream()
            .map(disk -> new BackupContents.Disk(disk.slot(), disk.sizeMb(), disk.fixed()))
            .toList(),
        excluded,
        ProxmoxVmInventory.osType(config.path("ostype").asString("")),
        identity(config));
  }

  @Override
  public List<BackupFailure> failuresSince(Instant since) {
    List<BackupFailure> failures = new ArrayList<>();
    for (String node : onlineNodes()) {
      for (JsonNode task :
          client.get(
              ProxmoxTrackedTasks.nodePath(node)
                  + "/tasks?typefilter=vzdump&errors=1&limit="
                  + FAILED_TASKS
                  + "&since="
                  + since.getEpochSecond())) {
        String status = task.path("status").asString("");
        if (status.startsWith("WARNINGS")) {
          continue;
        }
        Instant at = Instant.ofEpochSecond(task.path("starttime").asLong(0));
        List<BackupFailure> ofVms =
            tasks.log(node, task.path("upid").asString("")).stream()
                .map(VM_FAILED::matcher)
                .filter(Matcher::matches)
                .map(
                    line ->
                        new BackupFailure(
                            Integer.valueOf(line.group(1)), node, at, reason(line.group(2))))
                .toList();
        if (ofVms.isEmpty()) {
          failures.add(new BackupFailure(null, node, at, reason(status)));
        }
        failures.addAll(ofVms);
      }
    }
    return failures;
  }

  private static String reason(String text) {
    String reason = ProxmoxApiClient.redact(text);
    return reason.length() > MAX_REASON ? reason.substring(0, MAX_REASON) : reason;
  }

  // Work on one VM

  @Override
  public Backup backUp(BackupRequest request) {
    String node = ProxmoxVmLocator.require(client, request.vmid());
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("vmid", String.valueOf(request.vmid()));
    settings.put("storage", request.storage());
    settings.put("mode", "snapshot");
    settings.put("compress", "zstd");
    settings.put("remove", "0");
    settings.put("protected", request.isProtected() ? "1" : "0");
    settings.put("notes-template", literal(request.notes()));
    Task task =
        tasks.once(
            "backupTask",
            node,
            "vzdump",
            request.vmid(),
            () -> client.postForm(ProxmoxTrackedTasks.nodePath(node) + "/vzdump", settings));
    tasks.await(task, TRANSFER_TIMEOUT);
    return backups(request.storage(), request.vmid()).stream()
        .filter(backup -> request.notes().equals(backup.notes().strip()))
        .max(Comparator.comparing(Backup::madeAt))
        .orElseThrow(
            () -> new IllegalStateException("Proxmox made the backup but does not list it"));
  }

  /** In a template, a backslash and two braces mean something. */
  private static String literal(String notes) {
    return notes.replace("\\", "\\\\").replace("{{", "{ {");
  }

  @Override
  public void delete(String volume) {
    String storage = storageOf(volume);
    Backup backup =
        backups(storage).stream()
            .filter(found -> found.volume().equals(volume))
            .findFirst()
            .orElse(null);
    if (backup == null) {
      return;
    }
    String path = contentPath(storage) + "/" + ProxmoxApiClient.encodeSegment(volume);
    if (backup.isProtected()) {
      client.putForm(path, Map.of("protected", "0"));
    }
    String upid = client.delete(path).asString("");
    if (!upid.isBlank()) {
      tasks.await(new Task(nodeWith(storage), upid), DELETE_TIMEOUT);
    }
  }

  @Override
  public RestoredVm restoreAsNew(NewVmRestore request) {
    return restore.asNew(request);
  }

  @Override
  public RestoredVm restoreOver(int vmid, String volume) {
    return restore.over(vmid, volume);
  }

  static String storageOf(String volume) {
    int colon = volume.indexOf(':');
    if (colon < 1) {
      throw new IllegalArgumentException("Not a volume of a storage: " + volume);
    }
    return volume.substring(0, colon);
  }

  private String contentPath(String storage) {
    return ProxmoxTrackedTasks.nodePath(nodeWith(storage))
        + "/storage/"
        + ProxmoxApiClient.encodeSegment(storage)
        + "/content";
  }

  /** A node that can read the storage now. */
  private String nodeWith(String storage) {
    return nodesOfStorages.computeIfAbsent(
        storage,
        name ->
            onlineNodes().stream()
                .filter(node -> isActive(node, name))
                .findFirst()
                .orElseThrow(
                    () ->
                        new ProxmoxApiException(
                            ProxmoxApiException.Kind.NOT_FOUND,
                            -1,
                            "No node can use the storage " + name + " now")));
  }

  private boolean isActive(String node, String storage) {
    for (JsonNode row :
        client.get(ProxmoxTrackedTasks.nodePath(node) + "/storage?content=backup")) {
      if (storage.equals(row.path("storage").asString("")) && row.path("active").asInt(0) == 1) {
        return true;
      }
    }
    return false;
  }
}
