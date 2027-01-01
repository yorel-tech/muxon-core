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

import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Task;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

/**
 * Moves Proxmox QEMU VMs between the nodes of a cluster, and says beforehand what is against it.
 */
final class ProxmoxVmMoves {

  private static final String STEP = "move";
  private static final String TASK_TYPE = "qmigrate";
  private static final Duration POLL_INTERVAL = Duration.ofSeconds(2);

  /** Failed requests in a row before the move is given up on. The node may restart its API. */
  private static final int TOLERATED_FAILURES = 150;

  private static final Pattern DRIVE =
      Pattern.compile("(ide|sata|scsi|virtio|efidisk|tpmstate)\\d+");

  /** Such as "transferred 1.2 GiB of 4.0 GiB", for memory and for disks. */
  private static final Pattern TRANSFERRED =
      Pattern.compile("transferred ([\\d.]+) (\\w+) of ([\\d.]+) (\\w+)");

  private static final List<String> UNITS = List.of("B", "KiB", "MiB", "GiB", "TiB", "PiB");

  /** Storages that can send the snapshots of a stopped VM along with its disks. */
  private static final Set<String> SENDS_SNAPSHOTS = Set.of("zfspool", "btrfs");

  private final ProxmoxApiClient client;
  private final ProxmoxTrackedTasks tasks;
  private final ProxmoxTaskPoller.Sleeper sleeper;

  ProxmoxVmMoves(ProxmoxApiClient client, ProxmoxTaskPoller.Sleeper sleeper) {
    this.client = client;
    this.tasks = new ProxmoxTrackedTasks(client, sleeper);
    this.sleeper = sleeper;
  }

  static ProxmoxVmMoves connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmMoves(
        new ProxmoxApiClient(endpoint, ProxmoxVmPowerControl.withRealm(credentials)),
        duration -> Thread.sleep(duration.toMillis()));
  }

  // Check

  VmMoveCheck check(int vmid, List<VmMoveNode> targets) {
    String vm = path(ProxmoxVmLocator.require(client, vmid), vmid);
    JsonNode status = client.get(vm + "/status/current");
    JsonNode config = client.get(vm + "/config");
    JsonNode answer = client.get(vm + "/migrate");
    Map<String, JsonNode> storages = new HashMap<>();
    client.get("/storage").forEach(row -> storages.put(row.path("storage").asString(""), row));
    boolean running = "running".equals(status.path("status").asString(""));

    Set<String> always = new LinkedHashSet<>();
    Set<String> whileRunning = new LinkedHashSet<>();
    if (status.path("ha").path("managed").asInt(0) == 1) {
      always.add(
          "The HA manager of Proxmox controls this VM. Move it in Proxmox, or take it out of HA.");
    }
    String lock = config.path("lock").asString("");
    if (!lock.isEmpty()) {
      always.add("Proxmox has locked the VM (" + lock + ").");
    }
    LocalDisks disks = localDisks(answer, config);
    for (String cdrom : disks.cdroms()) {
      always.add(
          cdrom.contains(ProxmoxFirstBoot.SEED_PREFIX)
              ? "The first-boot disk is attached. Wait until first boot is done."
              : "An ISO on the storage \""
                  + storageOf(cdrom)
                  + "\" of its server is attached. Detach it first.");
    }
    if (!disks.volumes().isEmpty() && hasSnapshots(vm)) {
      boolean sendable =
          disks.volumes().stream()
              .allMatch(
                  volume ->
                      volume.endsWith(".qcow2")
                          || SENDS_SNAPSHOTS.contains(
                              storages
                                  .getOrDefault(storageOf(volume), MissingNode.getInstance())
                                  .path("type")
                                  .asString("")));
      if (sendable) {
        whileRunning.add(
            "It has snapshots, and its disks are on local storage. Delete the snapshots, or stop"
                + " the VM.");
      } else {
        always.add(
            "It has snapshots, and its disks are on local storage. Delete the snapshots first.");
      }
    }
    Set<String> mapped = names(answer.path("mapped-resources"));
    mapped.addAll(names(answer.path("mapped-resource-info")));
    Set<String> unmapped = names(answer.path("local_resources"));
    unmapped.removeAll(mapped);
    if (!unmapped.isEmpty()) {
      always.add("It uses hardware of its server (" + String.join(", ", unmapped) + ").");
    }
    if (!mapped.isEmpty()) {
      whileRunning.add(
          "It uses hardware of its server (" + String.join(", ", mapped) + "). Stop it first.");
    }

    Map<UUID, List<String>> byNode = new HashMap<>();
    for (VmMoveNode target : targets) {
      Set<String> against = new LinkedHashSet<>();
      for (String storage : storagesOf(config)) {
        if (!isOn(storages.get(storage), target.name())) {
          against.add("no storage " + storage);
        }
      }
      answer
          .path("not_allowed_nodes")
          .path(target.name())
          .properties()
          .forEach(entry -> against.add(reason(entry.getKey(), entry.getValue())));
      if (!against.isEmpty()) {
        byNode.put(target.id(), List.copyOf(against));
      }
    }
    List<String> now = new ArrayList<>(always);
    if (running) {
      now.addAll(whileRunning);
    }
    return new VmMoveCheck(running, now, List.copyOf(always), byNode, disks.bytes());
  }

  private record LocalDisks(List<String> volumes, List<String> cdroms, long bytes) {}

  /** What a move has to copy, and the CD-ROMs that it cannot. */
  private static LocalDisks localDisks(JsonNode answer, JsonNode config) {
    Set<String> cdromVolumes = new LinkedHashSet<>();
    config
        .properties()
        .forEach(
            entry -> {
              String value = entry.getValue().asString("");
              if (DRIVE.matcher(entry.getKey()).matches() && value.contains("media=cdrom")) {
                cdromVolumes.add(volumeOf(value));
              }
            });
    List<String> volumes = new ArrayList<>();
    List<String> cdroms = new ArrayList<>();
    long bytes = 0;
    for (JsonNode disk : answer.path("local_disks")) {
      String volume = disk.path("volid").asString("");
      boolean cdrom = disk.path("cdrom").asInt(0) == 1 || cdromVolumes.contains(volume);
      // Proxmox's own cloud-init disk is made again on the target.
      if (cdrom && !volume.contains("-cloudinit")) {
        cdroms.add(volume);
      } else {
        volumes.add(volume);
        bytes += disk.path("size").asLong(0);
      }
    }
    return new LocalDisks(volumes, cdroms, bytes);
  }

  private static Set<String> storagesOf(JsonNode config) {
    Set<String> storages = new LinkedHashSet<>();
    config
        .properties()
        .forEach(
            entry -> {
              String volume = volumeOf(entry.getValue().asString(""));
              if (DRIVE.matcher(entry.getKey()).matches() && volume.contains(":")) {
                storages.add(storageOf(volume));
              }
            });
    return storages;
  }

  /** A storage that the account cannot see is left to Proxmox to judge. */
  private static boolean isOn(JsonNode storage, String node) {
    if (storage == null) {
      return true;
    }
    String nodes = storage.path("nodes").asString("");
    return storage.path("disable").asInt(0) != 1
        && (nodes.isBlank() || List.of(nodes.split("[,;\\s]+")).contains(node));
  }

  private static String reason(String kind, JsonNode value) {
    List<String> names = new ArrayList<>(names(value));
    return switch (kind) {
      case "unavailable_storages" -> "no storage " + String.join(", ", names);
      case "unavailable-resources" -> "no hardware mapped as " + String.join(", ", names);
      case "blocking-ha-resources" -> "a rule of the HA manager";
      default -> kind.replace('_', ' ').replace('-', ' ');
    };
  }

  /** The entries of a list, or the keys of an object. */
  private static Set<String> names(JsonNode node) {
    Set<String> names = new LinkedHashSet<>();
    if (node.isObject()) {
      names.addAll(node.propertyNames());
    } else {
      node.forEach(entry -> names.add(entry.asString("")));
    }
    return names;
  }

  private boolean hasSnapshots(String vm) {
    for (JsonNode snapshot : client.get(vm + "/snapshot")) {
      if (!"current".equals(snapshot.path("name").asString(""))) {
        return true;
      }
    }
    return false;
  }

  private static String volumeOf(String drive) {
    return drive.split(",", 2)[0];
  }

  private static String storageOf(String volume) {
    return volume.split(":", 2)[0];
  }

  // Move

  VmMoveResult move(int vmid, VmMoveRequest request) {
    String target = request.target().name();
    Optional<Task> earlier = tasks.earlier(STEP, TASK_TYPE, vmid);
    String before = ProxmoxVmLocator.require(client, vmid);
    if (earlier.isEmpty() && before.equals(target)) {
      return VmMoveResult.moved(request.targetNodeId());
    }
    Task task = earlier.orElseGet(() -> start(vmid, before, target));
    Ending ending = follow(task, request);
    Optional<UUID> now =
        ProxmoxVmLocator.find(client, vmid)
            .flatMap(
                name ->
                    request.nodes().stream()
                        .filter(node -> node.name().equals(name))
                        .map(VmMoveNode::id)
                        .findFirst());
    if (now.filter(request.targetNodeId()::equals).isPresent()) {
      return VmMoveResult.moved(request.targetNodeId());
    }
    UUID node = now.orElse(null);
    return switch (ending) {
      case CANCELLED -> VmMoveResult.cancelled(node);
      case TOO_LONG ->
          VmMoveResult.failed(
              node, "The move took longer than " + minutes(request.timeout()) + " and was stopped");
      case ENDED -> VmMoveResult.failed(node, failure(task));
    };
  }

  private static String minutes(Duration duration) {
    return duration.toMinutes() + " minutes";
  }

  private Task start(int vmid, String node, String target) {
    String vm = path(node, vmid);
    boolean running =
        "running".equals(client.get(vm + "/status/current").path("status").asString(""));
    JsonNode answer = client.get(vm + "/migrate");
    Map<String, String> options = new LinkedHashMap<>();
    options.put("target", target);
    if (running) {
      options.put("online", "1");
      if (answer.path("has-dbus-vmstate").asInt(0) == 1) {
        options.put("with-conntrack-state", "1");
      }
    }
    if (!answer.path("local_disks").isEmpty()) {
      options.put("with-local-disks", "1");
    }
    return tasks.start(STEP, node, () -> client.postForm(vm + "/migrate", options));
  }

  private enum Ending {
    ENDED,
    CANCELLED,
    TOO_LONG
  }

  /** Waits until Proxmox has ended the task, also after it was told to stop. */
  private Ending follow(Task task, VmMoveRequest request) {
    String path =
        ProxmoxTrackedTasks.nodePath(task.node())
            + "/tasks/"
            + ProxmoxApiClient.encodeSegment(task.upid());
    long deadline = System.nanoTime() + request.timeout().toNanos();
    Ending ending = Ending.ENDED;
    int failures = 0;
    int line = 0;
    while (true) {
      try {
        if ("stopped".equals(client.get(path + "/status").path("status").asString(""))) {
          return ending;
        }
        if (ending == Ending.ENDED) {
          if (request.watcher().isCancelled()) {
            ending = Ending.CANCELLED;
          } else if (System.nanoTime() >= deadline) {
            ending = Ending.TOO_LONG;
          }
          if (ending != Ending.ENDED) {
            client.delete(path);
          }
        }
        JsonNode log = client.get(path + "/log?start=" + line + "&limit=500");
        line += log.size();
        percent(log).ifPresent(request.watcher()::progress);
        failures = 0;
      } catch (ProxmoxApiException e) {
        if (e.kind() == ProxmoxApiException.Kind.NOT_FOUND
            || e.getMessage().contains("no such task")) {
          return ending;
        }
        if (!e.retryable() || ++failures > TOLERATED_FAILURES) {
          throw e;
        }
      }
      try {
        sleeper.sleep(POLL_INTERVAL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while the VM was being moved", e);
      }
    }
  }

  /** How much of the disk or memory that Proxmox copies right now is done. */
  private static Optional<Integer> percent(JsonNode log) {
    Integer latest = null;
    for (JsonNode line : log) {
      Matcher matcher = TRANSFERRED.matcher(line.path("t").asString(""));
      if (matcher.find()) {
        double done = bytes(matcher.group(1), matcher.group(2));
        double total = bytes(matcher.group(3), matcher.group(4));
        latest = total <= 0 ? latest : (int) Math.min(99, 100 * done / total);
      }
    }
    return Optional.ofNullable(latest);
  }

  private static double bytes(String number, String unit) {
    return Double.parseDouble(number) * Math.pow(1024, Math.max(0, UNITS.indexOf(unit)));
  }

  /** Its log says more than how the task ended, which is mostly "migration aborted". */
  private String failure(Task task) {
    try {
      Optional<String> reason =
          tasks.log(task.node(), task.upid()).stream()
              .filter(line -> line.contains("ERROR: ") && !line.contains("migration aborted"))
              .map(line -> line.substring(line.indexOf("ERROR: ") + "ERROR: ".length()))
              .findFirst();
      if (reason.isPresent()) {
        return ProxmoxApiClient.redact(reason.get());
      }
      tasks.await(task, Duration.ofMinutes(1));
      return "Proxmox reports that the move worked, but the VM is not on the new server";
    } catch (ProxmoxApiException e) {
      return e.getMessage();
    }
  }

  private static String path(String node, int vmid) {
    return ProxmoxTrackedTasks.nodePath(node) + "/qemu/" + vmid;
  }
}
