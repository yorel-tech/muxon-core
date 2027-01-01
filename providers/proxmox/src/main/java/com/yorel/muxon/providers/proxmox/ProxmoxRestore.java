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

import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.providers.backup.NewVmRestore;
import com.yorel.muxon.providers.backup.RestoreNotStartedException;
import com.yorel.muxon.providers.backup.RestoredVm;
import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Task;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Restores Proxmox backups. Each step can be repeated after a worker died: the restore task itself
 * runs once, and the steps after it only set what has to be there in the end.
 */
final class ProxmoxRestore {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxRestore.class);

  private static final Duration SNAPSHOT_TIMEOUT = Duration.ofMinutes(30);
  private static final Pattern NIC = Pattern.compile("net\\d+");
  private static final Pattern DISK =
      Pattern.compile("(scsi|virtio|sata|ide|efidisk|tpmstate)\\d+");
  private static final String TASK_TYPE = "qmrestore";
  private static final String RESTORE = "restoreTask";
  private static final String VMID = "restoreVmid";
  private static final String KEPT_CONFIG = "keptConfig";
  private static final String KEPT_RULES = "keptRules";
  private static final String REPLACED_DISKS = "replacedDisks";

  private final ProxmoxApiClient client;
  private final String cluster;
  private final ProxmoxTrackedTasks tasks;
  private final Duration timeout;

  /** What the VM keeps. When another worker began the restore, the checkpoint has it. */
  private Map<String, String> keptConfig;

  private List<Map<String, String>> keptRules;

  /** The volumes that the restore replaces. */
  private List<String> replacedDisks;

  ProxmoxRestore(
      ProxmoxApiClient client, String cluster, ProxmoxTrackedTasks tasks, Duration timeout) {
    this.client = client;
    this.cluster = cluster;
    this.tasks = tasks;
    this.timeout = timeout;
  }

  // As a new VM

  RestoredVm asNew(NewVmRestore request) {
    int vmid;
    Task task;
    Optional<Integer> earlier =
        CommandCheckpoint.current().state().get(VMID) instanceof Number number
            ? Optional.of(number.intValue())
            : Optional.empty();
    Optional<Task> running = earlier.flatMap(id -> tasks.earlier(RESTORE, TASK_TYPE, id));
    if (running.isPresent()) {
      vmid = earlier.get();
      task = running.get();
    } else {
      ProxmoxVmidClaim.Claimed<Task> claimed = claim(request);
      vmid = claimed.vmid();
      task = claimed.result();
    }
    try {
      tasks.await(task, timeout);
      String node = ProxmoxVmLocator.require(client, vmid);
      Map<Integer, String> nics = new TreeMap<>();
      for (int i = 0; i < request.nics().size(); i++) {
        nics.put(i, request.nics().get(i));
      }
      String notes = ProxmoxVmBuild.ownerNote(request.vmId());
      configure(
          node, vmid, ProxmoxVmProvider.proxmoxName(request.name(), request.vmId()), notes, nics);
      removeDevices(node, vmid);
      // The rules in the backup are for the network cards that it had.
      deleteRules(node, vmid);
      return new RestoredVm(vmid, node);
    } catch (ProxmoxApiException e) {
      if (e.kind() != ProxmoxApiException.Kind.TIMEOUT
          && e.kind() != ProxmoxApiException.Kind.NETWORK) {
        discard(vmid);
      }
      throw e;
    }
  }

  private ProxmoxVmidClaim.Claimed<Task> claim(NewVmRestore request) {
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("archive", request.volume());
    settings.put("unique", "1");
    if (request.diskStorage() != null) {
      settings.put("storage", request.diskStorage());
    }
    String vms = ProxmoxTrackedTasks.nodePath(request.node()) + "/qemu";
    try {
      return ProxmoxVmidClaim.claim(
          cluster,
          request.heldNumbers(),
          () -> Integer.parseInt(client.get("/cluster/nextid").asString("")),
          vmid -> {
            CommandCheckpoint.current().put(Map.of(VMID, vmid));
            settings.put("vmid", String.valueOf(vmid));
            return tasks.start(RESTORE, request.node(), () -> client.postForm(vms, settings));
          });
    } catch (Exception e) {
      Interruptions.rethrow(e);
      throw e instanceof RuntimeException failure ? failure : new IllegalStateException(e);
    }
  }

  /** Removes what a failed restore left. The number was free before, so nothing else is there. */
  private void discard(int vmid) {
    try {
      String node = ProxmoxVmLocator.find(client, vmid).orElse(null);
      if (node != null) {
        String upid = client.delete(vmPath(node, vmid)).asString("");
        tasks.await(new Task(node, upid), SNAPSHOT_TIMEOUT);
      }
    } catch (ProxmoxApiException e) {
      logger.warn("VM {} is left from a failed restore: {}", vmid, e.getMessage());
    }
  }

  // Over a VM

  RestoredVm over(int vmid, String volume) {
    String node = ProxmoxVmLocator.require(client, vmid);
    Task task =
        tasks.earlier(RESTORE, TASK_TYPE, vmid).orElseGet(() -> replace(node, vmid, volume));
    try {
      tasks.await(task, timeout);
    } catch (ProxmoxApiException e) {
      if (e.kind() != ProxmoxApiException.Kind.TIMEOUT) {
        // The next restore keeps what the VM has then, which must not be what the backup had.
        tryToGiveBack(node, vmid);
      }
      throw e;
    }
    giveBack(node, vmid);
    deleteLeftDisks(node, vmid);
    return new RestoredVm(vmid, node);
  }

  /** Starts to replace the VM. */
  private Task replace(String node, int vmid, String volume) {
    boolean snapshotsDeleted = false;
    try {
      String status = client.get(vmPath(node, vmid) + "/status/current").path("status").asString();
      if (!"stopped".equals(status)) {
        throw new IllegalStateException("Stop the VM before you restore a backup over it");
      }
      keep(node, vmid);
      snapshotsDeleted = true;
      deleteSnapshots(node, vmid);
      return tasks.start(
          RESTORE,
          node,
          () ->
              client.postForm(
                  ProxmoxTrackedTasks.nodePath(node) + "/qemu",
                  Map.of("vmid", String.valueOf(vmid), "archive", volume, "force", "1")));
    } catch (IllegalStateException e) {
      throw new RestoreNotStartedException(e.getMessage(), snapshotsDeleted, e);
    } catch (ProxmoxApiException e) {
      // Without an answer the restore may have begun all the same.
      if (e.kind() == ProxmoxApiException.Kind.TIMEOUT
          || e.kind() == ProxmoxApiException.Kind.NETWORK) {
        throw e;
      }
      throw new RestoreNotStartedException(e.getMessage(), snapshotsDeleted, e);
    }
  }

  private void keep(String node, int vmid) {
    JsonNode config = client.get(vmPath(node, vmid) + "/config");
    Map<String, String> kept = new LinkedHashMap<>();
    List<String> disks = new ArrayList<>();
    for (String key : config.propertyNames()) {
      String value = config.path(key).asString("");
      // A disk that is left out of backups is in none, so it must survive.
      if (DISK.matcher(key).matches()
          && !value.contains("media=cdrom")
          && !List.of(value.split(",")).contains("backup=0")) {
        disks.add(value.split(",", 2)[0]);
      }
      if (NIC.matcher(key).matches() || "name".equals(key) || "description".equals(key)) {
        kept.put(key, value);
      }
    }
    List<Map<String, String>> rules =
        new ProxmoxFirewallAdmin(client)
            .listVmRules(node, vmid).stream()
                .sorted(Comparator.comparing(rule -> rule.pos() == null ? 0 : rule.pos()))
                .map(FirewallRule::toParams)
                .toList();
    CommandCheckpoint.current()
        .put(Map.of(KEPT_CONFIG, kept, KEPT_RULES, rules, REPLACED_DISKS, disks));
    replacedDisks = disks;
    keptConfig = kept;
    keptRules = rules;
  }

  private void tryToGiveBack(String node, int vmid) {
    try {
      giveBack(node, vmid);
    } catch (ProxmoxApiException e) {
      logger.warn("VM {} has not got its settings back: {}", vmid, e.getMessage());
    }
  }

  @SuppressWarnings("unchecked")
  private void giveBack(String node, int vmid) {
    Map<String, Object> state = CommandCheckpoint.current().state();
    Map<String, String> config =
        keptConfig != null ? keptConfig : (Map<String, String>) state.get(KEPT_CONFIG);
    List<Map<String, String>> rules =
        keptRules != null ? keptRules : (List<Map<String, String>>) state.get(KEPT_RULES);
    if (config == null || rules == null) {
      throw new IllegalStateException("The settings that the VM had are not known");
    }
    Map<Integer, String> nics =
        config.entrySet().stream()
            .filter(entry -> NIC.matcher(entry.getKey()).matches())
            .collect(
                Collectors.toMap(
                    entry -> Integer.valueOf(entry.getKey().substring("net".length())),
                    Map.Entry::getValue));
    configure(node, vmid, config.get("name"), config.get("description"), nics);
    deleteRules(node, vmid);
    // Proxmox puts a new rule before the others.
    for (int i = rules.size() - 1; i >= 0; i--) {
      Map<String, String> rule = new LinkedHashMap<>(rules.get(i));
      rule.remove("pos");
      client.postForm(vmPath(node, vmid) + "/firewall/rules", rule);
    }
  }

  /**
   * Proxmox detaches a disk that the VM got after the backup, and keeps it. Nobody would see or
   * count it there.
   */
  @SuppressWarnings("unchecked")
  private void deleteLeftDisks(String node, int vmid) {
    List<String> replaced =
        replacedDisks != null
            ? replacedDisks
            : (List<String>)
                CommandCheckpoint.current().state().getOrDefault(REPLACED_DISKS, List.of());
    try {
      JsonNode config = client.get(vmPath(node, vmid) + "/config");
      List<String> left =
          config.propertyNames().stream()
              .filter(key -> key.startsWith("unused"))
              .filter(key -> replaced.contains(config.path(key).asString("")))
              .toList();
      if (!left.isEmpty()) {
        client.putForm(vmPath(node, vmid) + "/config", Map.of("delete", String.join(",", left)));
      }
    } catch (ProxmoxApiException e) {
      logger.warn("VM {} still has a disk from before its restore: {}", vmid, e.getMessage());
    }
  }

  private void deleteSnapshots(String node, int vmid) {
    String path = vmPath(node, vmid) + "/snapshot";
    List<JsonNode> snapshots = new ArrayList<>();
    client.get(path).forEach(snapshots::add);
    snapshots.removeIf(snapshot -> "current".equals(snapshot.path("name").asString("")));
    snapshots.sort(
        Comparator.comparingLong((JsonNode snapshot) -> snapshot.path("snaptime").asLong(0))
            .reversed());
    for (JsonNode snapshot : snapshots) {
      String name = ProxmoxApiClient.encodeSegment(snapshot.path("name").asString(""));
      String upid = client.delete(path + "/" + name).asString("");
      tasks.await(new Task(node, upid), SNAPSHOT_TIMEOUT);
    }
  }

  // Both

  /** Sets name, notes and network cards, and empties the CD drives. */
  private void configure(
      String node, int vmid, String name, String notes, Map<Integer, String> nics) {
    JsonNode config = client.get(vmPath(node, vmid) + "/config");
    Map<String, String> changes = new LinkedHashMap<>();
    List<String> remove = new ArrayList<>();
    for (String key : config.propertyNames()) {
      String value = config.path(key).asString("");
      if (NIC.matcher(key).matches()
          && !nics.containsKey(Integer.valueOf(key.substring("net".length())))) {
        remove.add(key);
      } else if (value.contains("media=cdrom")
          && !value.contains("cloudinit")
          && !value.startsWith("none")) {
        // The image can be gone, which would keep the VM from starting.
        changes.put(key, "none,media=cdrom");
      }
    }
    nics.forEach((slot, device) -> changes.put("net" + slot, device));
    if (name != null) {
      changes.put("name", name);
    }
    if (notes != null) {
      changes.put("description", notes);
    } else if (config.hasNonNull("description")) {
      remove.add("description");
    }
    if (!remove.isEmpty()) {
      changes.put("delete", String.join(",", remove));
    }
    client.putForm(vmPath(node, vmid) + "/config", changes);
  }

  /** The devices of the VM in the backup belong to that VM, and a new one must ask for its own. */
  private void removeDevices(String node, int vmid) {
    List<String> devices =
        client.get(vmPath(node, vmid) + "/config").propertyNames().stream()
            .filter(key -> key.matches("hostpci\\d+"))
            .toList();
    if (!devices.isEmpty()) {
      client.putForm(vmPath(node, vmid) + "/config", Map.of("delete", String.join(",", devices)));
    }
  }

  private void deleteRules(String node, int vmid) {
    ProxmoxFirewallAdmin firewall = new ProxmoxFirewallAdmin(client);
    firewall.listVmRules(node, vmid).stream()
        .filter(rule -> rule.pos() != null)
        // Deleting a rule moves the ones after it up.
        .sorted(Comparator.comparing(FirewallRule::pos).reversed())
        .forEach(rule -> firewall.deleteVmRule(node, vmid, rule.pos()));
  }

  private static String vmPath(String node, int vmid) {
    return ProxmoxTrackedTasks.nodePath(node) + "/qemu/" + vmid;
  }
}
