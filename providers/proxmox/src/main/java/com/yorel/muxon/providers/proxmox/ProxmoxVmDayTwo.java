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

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.providers.VmInfo;
import com.yorel.muxon.providers.VmResizeRequest;
import com.yorel.muxon.providers.VmResizeResult;
import com.yorel.muxon.providers.VmSnapshotRequest;
import com.yorel.muxon.providers.VmTuning;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Task;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskOutcome;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskResult;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import com.yorel.muxon.spi.queue.CommandInterruptedException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

/** Resize and snapshots of Proxmox QEMU VMs. */
final class ProxmoxVmDayTwo {

  private static final Duration TASK_TIMEOUT = Duration.ofMinutes(5);

  /** Snapshots with memory, and rollbacks to them, copy the whole guest memory. */
  private static final Duration SNAPSHOT_TIMEOUT = Duration.ofMinutes(15);

  static final String MANAGED_TAG = "muxon";
  static final String MANAGED_NOTE =
      "**Managed by Muxon.** Do not move, change or delete this VM here. Use Muxon instead.";

  private static final String CPU_WEIGHT = "cpuunits";
  private static final String MINIMUM_MEMORY = "balloon";
  private static final String KEPT_DEVICES = "keptDevices";

  private final ProxmoxApiClient client;
  private final ProxmoxTaskPoller tasks;

  ProxmoxVmDayTwo(ProxmoxApiClient client) {
    this(client, duration -> Thread.sleep(duration.toMillis()));
  }

  ProxmoxVmDayTwo(ProxmoxApiClient client, ProxmoxTaskPoller.Sleeper sleeper) {
    this.client = client;
    this.tasks = new ProxmoxTaskPoller(client, ProxmoxTaskPoller.DEFAULT_POLL_INTERVAL, sleeper);
  }

  static ProxmoxVmDayTwo connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmDayTwo(
        new ProxmoxApiClient(endpoint, ProxmoxVmPowerControl.withRealm(credentials)));
  }

  private record Location(String node, int vmid) {
    String path() {
      return "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid;
    }
  }

  /**
   * Changes CPUs and memory, which needs a stopped VM, and then grows disks, which does not.
   * Reports what was applied, also when a later step fails.
   */
  VmResizeResult resize(int vmid, VmResizeRequest request) {
    Integer cpus = null;
    Integer memoryMb = null;
    Map<Integer, Long> disks = new TreeMap<>();
    try {
      Location vm = locate(vmid);
      if (request.cpus() != null || request.memoryMb() != null) {
        if (!"stopped"
            .equals(client.get(vm.path() + "/status/current").path("status").asString(""))) {
          return VmResizeResult.failure("Stop the VM before you change its CPUs or memory");
        }
        Map<String, String> config = new HashMap<>();
        if (request.cpus() != null) {
          config.put("cores", String.valueOf(request.cpus()));
          config.put("sockets", "1");
        }
        if (request.memoryMb() != null) {
          config.put("memory", String.valueOf(request.memoryMb()));
          // Proxmox refuses less memory than the minimum that was set for a guarantee.
          if (client.get(vm.path() + "/config").path(MINIMUM_MEMORY).asLong(0)
              > request.memoryMb()) {
            config.put(MINIMUM_MEMORY, String.valueOf(request.memoryMb()));
          }
        }
        client.putForm(vm.path() + "/config", config);
        cpus = request.cpus();
        memoryMb = request.memoryMb();
      }
      ProxmoxDiskResizer resizer = new ProxmoxDiskResizer(client);
      for (Map.Entry<Integer, Long> disk : new TreeMap<>(request.diskSizesMb()).entrySet()) {
        resizer.growTo(vm.node(), vmid, "scsi" + disk.getKey(), disk.getValue());
        disks.put(disk.getKey(), disk.getValue());
      }
      return new VmResizeResult(cpus, memoryMb, disks, null);
    } catch (CommandInterruptedException e) {
      throw e;
    } catch (RuntimeException e) {
      return new VmResizeResult(cpus, memoryMb, disks, "Failed to resize VM: " + e.getMessage());
    }
  }

  /** Puts the tag and the note of Muxon on the VM, next to what others wrote. */
  void mark(int vmid) {
    String path = locate(vmid).path() + "/config";
    JsonNode config = client.get(path);
    Map<String, String> changes = new HashMap<>();
    String notes = config.path("description").asString("");
    if (notes.lines().noneMatch(line -> line.strip().equals(MANAGED_NOTE))) {
      // An empty line, because Proxmox shows the notes as Markdown.
      changes.put("description", notes.isBlank() ? MANAGED_NOTE : MANAGED_NOTE + "\n\n" + notes);
    }
    if (config.hasNonNull("digest")) {
      changes.put("digest", config.path("digest").asString());
    }
    List<String> tags =
        new ArrayList<>(List.of(config.path("tags").asString("").strip().split("[;, ]+")));
    tags.removeIf(String::isBlank);
    if (tags.contains(MANAGED_TAG)) {
      if (changes.containsKey("description")) {
        client.putForm(path, changes);
      }
      return;
    }
    tags.add(MANAGED_TAG);
    Map<String, String> withTag = new HashMap<>(changes);
    withTag.put("tags", String.join(";", tags));
    try {
      client.putForm(path, withTag);
    } catch (ProxmoxApiException e) {
      // Administrators can keep tags to themselves.
      if (!changes.containsKey("description") || e.httpStatus() != 403) {
        throw e;
      }
      client.putForm(path, changes);
    }
  }

  /** Sets the CPU weight and the memory that Proxmox leaves the VM, also while it runs. */
  void tune(int vmid, VmTuning tuning) {
    Map<String, String> config = new HashMap<>();
    List<String> defaults = new ArrayList<>();
    set(config, defaults, CPU_WEIGHT, tuning.cpuWeight());
    set(config, defaults, MINIMUM_MEMORY, tuning.minimumMemoryMb());
    if (!defaults.isEmpty()) {
      config.put("delete", String.join(",", defaults));
    }
    client.putForm(locate(vmid).path() + "/config", config);
  }

  private static void set(
      Map<String, String> config, List<String> defaults, String option, Number value) {
    if (value == null) {
      defaults.add(option);
    } else {
      config.put(option, value.toString());
    }
  }

  void createSnapshot(int vmid, VmSnapshotRequest request) {
    Location vm = locate(vmid);
    // A repeated command finds the snapshot already there.
    if (hasSnapshot(vm, request.snapshotName())) {
      return;
    }
    Map<String, String> params = new HashMap<>();
    params.put("snapname", request.snapshotName());
    if (request.description() != null) {
      params.put("description", request.description());
    }
    params.put("vmstate", request.includeMemory() ? "1" : "0");
    await(
        new Task(vm.node(), upid(client.postForm(vm.path() + "/snapshot", params))),
        SNAPSHOT_TIMEOUT);
  }

  void deleteSnapshot(int vmid, VmSnapshotRequest request) {
    Location vm = locate(vmid);
    if (!hasSnapshot(vm, request.snapshotName())) {
      return;
    }
    await(new Task(vm.node(), upid(client.delete(snapshotPath(vm, request)))), TASK_TIMEOUT);
  }

  /** Rolls the VM back. It ends up running only if the snapshot holds memory. */
  VmInfo revertSnapshot(int vmid, VmSnapshotRequest request) {
    Location vm = locate(vmid);
    Map<String, String> devices = keptDevices(vm);
    // Rolling back again would lose what the VM has written since.
    Task rollback =
        tasks.submitOnce(
            "rollback",
            vm.node(),
            () -> upid(client.postForm(snapshotPath(vm, request) + "/rollback", Map.of())));
    await(rollback, SNAPSHOT_TIMEOUT);
    giveBack(vm, devices);
    boolean running =
        "running".equals(client.get(vm.path() + "/status/current").path("status").asString(""));
    return VmInfo.builder()
        .externalVmId(String.valueOf(vmid))
        .status(running ? VmStatus.ACTIVE : VmStatus.STOPPED)
        .powerState(running ? VmPowerState.ON : VmPowerState.OFF)
        .ipAddresses(List.of())
        .metadata(Map.of("provider", "proxmox", "node", vm.node()))
        .lastUpdated(Instant.now())
        .build();
  }

  /**
   * The devices that the VM has before the rollback. The snapshot has those of its day, which
   * another VM may have by now.
   */
  @SuppressWarnings("unchecked")
  private Map<String, String> keptDevices(Location vm) {
    CommandCheckpoint checkpoint = CommandCheckpoint.current();
    if (checkpoint.state().get(KEPT_DEVICES) instanceof Map<?, ?> kept) {
      return (Map<String, String>) kept;
    }
    Map<String, String> devices = ProxmoxPassthrough.in(client.get(vm.path() + "/config"));
    checkpoint.put(Map.of(KEPT_DEVICES, devices));
    return devices;
  }

  private void giveBack(Location vm, Map<String, String> devices) {
    Map<String, String> changes = new HashMap<>();
    List<String> remove = new ArrayList<>();
    ProxmoxPassthrough.restore(client.get(vm.path() + "/config"), devices, changes, remove);
    if (!remove.isEmpty()) {
      changes.put("delete", String.join(",", remove));
    }
    if (!changes.isEmpty()) {
      client.putForm(vm.path() + "/config", changes);
    }
  }

  private static String snapshotPath(Location vm, VmSnapshotRequest request) {
    return vm.path() + "/snapshot/" + ProxmoxApiClient.encodeSegment(request.snapshotName());
  }

  private boolean hasSnapshot(Location vm, String name) {
    for (JsonNode snapshot : client.get(vm.path() + "/snapshot")) {
      if (name.equals(snapshot.path("name").asString(""))) {
        return true;
      }
    }
    return false;
  }

  private static String upid(JsonNode task) {
    String upid = task.asString("");
    if (upid.isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox returned no task");
    }
    return upid;
  }

  private void await(Task task, Duration timeout) {
    TaskResult result = tasks.await(task.node(), task.upid(), timeout);
    if (result.succeededOrWarned()) {
      return;
    }
    if (result.outcome() == TaskOutcome.TIMEOUT) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.TIMEOUT, -1, "The Proxmox task is still running");
    }
    throw new ProxmoxApiException(
        ProxmoxApiException.Kind.SERVER_ERROR,
        -1,
        result.outcome() == TaskOutcome.TASK_LOST
            ? "The task is unknown to the node"
            : ProxmoxApiClient.redact(result.exitStatus()));
  }

  /** Also waits for what an earlier attempt at the command has started. */
  private Location locate(int vmid) {
    tasks.awaitEarlier(SNAPSHOT_TIMEOUT);
    return new Location(ProxmoxVmLocator.require(client, vmid), vmid);
  }
}
