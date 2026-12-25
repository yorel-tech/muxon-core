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
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskOutcome;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskResult;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Power operations for Proxmox QEMU VMs.
 *
 * <p>Each operation looks up the node that currently hosts the VM, runs the Proxmox task, and
 * returns only once the VM is observed in the requested state. A finished task is not enough: a
 * reboot task ends before Proxmox starts the VM again, and tasks for HA-managed VMs only queue the
 * request.
 *
 * <p>Operations are idempotent. Asking for a state the VM is already in succeeds, so a command that
 * is delivered twice, or a VM that was changed directly in Proxmox, does not end in an error.
 */
final class ProxmoxVmPowerControl {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxVmPowerControl.class);

  /** How long the guest gets to shut down cleanly before it is powered off or reset. */
  static final Duration GUEST_SHUTDOWN_TIMEOUT = Duration.ofSeconds(60);

  private static final Duration TASK_TIMEOUT = Duration.ofMinutes(5);

  /** Suspending and resuming copy the whole guest memory to or from storage. */
  private static final Duration MEMORY_TASK_TIMEOUT = Duration.ofMinutes(15);

  private static final Duration STATE_TIMEOUT = Duration.ofMinutes(2);

  private enum State {
    RUNNING(VmStatus.ACTIVE, VmPowerState.ON),
    PAUSED(VmStatus.SUSPENDED, VmPowerState.SUSPENDED),
    HIBERNATED(VmStatus.SUSPENDED, VmPowerState.SUSPENDED),
    STOPPED(VmStatus.STOPPED, VmPowerState.OFF);

    private final VmStatus status;
    private final VmPowerState powerState;

    State(VmStatus status, VmPowerState powerState) {
      this.status = status;
      this.powerState = powerState;
    }
  }

  private record VmLocation(String node, int vmid) {
    String path(String action) {
      return "/nodes/"
          + ProxmoxApiClient.encodeSegment(node)
          + "/qemu/"
          + vmid
          + "/status/"
          + action;
    }
  }

  private final ProxmoxApiClient client;
  private final ProxmoxTaskPoller tasks;
  private final ProxmoxTaskPoller.Sleeper sleeper;
  private final Duration stateTimeout;

  ProxmoxVmPowerControl(ProxmoxApiClient client) {
    this(client, duration -> Thread.sleep(duration.toMillis()), STATE_TIMEOUT);
  }

  ProxmoxVmPowerControl(
      ProxmoxApiClient client, ProxmoxTaskPoller.Sleeper sleeper, Duration stateTimeout) {
    this.client = client;
    this.tasks = new ProxmoxTaskPoller(client, ProxmoxTaskPoller.DEFAULT_POLL_INTERVAL, sleeper);
    this.sleeper = sleeper;
    this.stateTimeout = stateTimeout;
  }

  static ProxmoxVmPowerControl connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmPowerControl(new ProxmoxApiClient(endpoint, withRealm(credentials)));
  }

  /** The VM's node and state, without changing it. */
  VmInfo info(int vmid) {
    VmLocation vm = locate(vmid);
    return info(vm, currentState(vm));
  }

  /** Starts the VM. A suspended VM continues from its saved state. */
  VmInfo start(int vmid) {
    VmLocation vm = locate(vmid);
    ensureRunning(vm, currentState(vm));
    return waitFor(vm, State.RUNNING);
  }

  /** Shuts the guest down cleanly and powers the VM off if it has not stopped in time. */
  VmInfo stop(int vmid) {
    VmLocation vm = locate(vmid);
    State state = currentState(vm);
    if (state == State.RUNNING || state == State.PAUSED) {
      run(
          vm,
          "shutdown",
          Map.of("timeout", seconds(GUEST_SHUTDOWN_TIMEOUT), "forceStop", "1"),
          TASK_TIMEOUT);
      return waitFor(vm, State.STOPPED);
    }
    return info(vm, State.STOPPED);
  }

  /**
   * Reboots the guest cleanly and resets the VM if it does not shut down in time. A stopped VM is
   * started.
   */
  VmInfo restart(int vmid) {
    VmLocation vm = locate(vmid);
    State state = currentState(vm);
    ensureRunning(vm, state);
    if (state != State.STOPPED) {
      waitFor(vm, State.RUNNING);
      reboot(vm);
    }
    return waitFor(vm, State.RUNNING);
  }

  /** Saves the guest memory to storage and stops the VM, so it survives a host reboot. */
  VmInfo suspend(int vmid) {
    VmLocation vm = locate(vmid);
    State state = currentState(vm);
    switch (state) {
      case RUNNING -> {
        run(vm, "suspend", Map.of("todisk", "1"), MEMORY_TASK_TIMEOUT);
        return waitFor(vm, State.HIBERNATED);
      }
      case PAUSED, HIBERNATED -> {
        return info(vm, state);
      }
      default -> throw new IllegalStateException("VM is not running");
    }
  }

  /** Continues a suspended VM. */
  VmInfo resume(int vmid) {
    VmLocation vm = locate(vmid);
    State state = currentState(vm);
    if (state == State.STOPPED) {
      throw new IllegalStateException("VM is not suspended");
    }
    ensureRunning(vm, state);
    return waitFor(vm, State.RUNNING);
  }

  private void ensureRunning(VmLocation vm, State state) {
    switch (state) {
      case STOPPED -> run(vm, "start", Map.of(), TASK_TIMEOUT);
      case PAUSED, HIBERNATED -> run(vm, "resume", Map.of(), MEMORY_TASK_TIMEOUT);
      default -> logger.debug("Proxmox VM {} is already running", vm.vmid());
    }
  }

  private void reboot(VmLocation vm) {
    String upid = submit(vm, "reboot", Map.of("timeout", seconds(GUEST_SHUTDOWN_TIMEOUT)));
    TaskResult result = tasks.await(vm.node(), upid, TASK_TIMEOUT);
    if (result.outcome() != TaskOutcome.FAILED || succeeded(result)) {
      requireSuccess("reboot", result);
      return;
    }
    logger.warn(
        "Clean reboot of Proxmox VM {} failed ({}); forcing it",
        vm.vmid(),
        ProxmoxApiClient.redact(result.exitStatus()));
    if (currentState(vm) == State.STOPPED) {
      run(vm, "start", Map.of(), TASK_TIMEOUT);
    } else {
      run(vm, "reset", Map.of(), TASK_TIMEOUT);
    }
  }

  private void run(VmLocation vm, String action, Map<String, String> params, Duration timeout) {
    String upid = submit(vm, action, params);
    requireSuccess(action, tasks.await(vm.node(), upid, timeout));
  }

  private String submit(VmLocation vm, String action, Map<String, String> params) {
    String upid = client.postForm(vm.path(action), params).asString("");
    if (upid.isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox returned no task for VM " + action);
    }
    return upid;
  }

  private static void requireSuccess(String action, TaskResult result) {
    if (succeeded(result)) {
      return;
    }
    if (result.outcome() == TaskOutcome.TIMEOUT) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.TIMEOUT, -1, "Proxmox VM " + action + " is still running");
    }
    String detail =
        result.outcome() == TaskOutcome.TASK_LOST
            ? "the task is unknown to the node"
            : ProxmoxApiClient.redact(result.exitStatus());
    throw new ProxmoxApiException(
        ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox VM " + action + " failed: " + detail);
  }

  /** Proxmox ends a task that worked but logged warnings with "WARNINGS: n" instead of "OK". */
  private static boolean succeeded(TaskResult result) {
    return result.succeeded()
        || (result.exitStatus() != null && result.exitStatus().startsWith("WARNINGS:"));
  }

  /** VMs move between nodes, so the node is looked up for every operation. */
  private VmLocation locate(int vmid) {
    for (JsonNode row : client.get("/cluster/resources?type=vm")) {
      if ("qemu".equals(row.path("type").asString("")) && row.path("vmid").asInt(-1) == vmid) {
        return new VmLocation(row.path("node").asString(""), vmid);
      }
    }
    throw new ProxmoxApiException(
        ProxmoxApiException.Kind.NOT_FOUND, -1, "VM " + vmid + " not found on the Proxmox cluster");
  }

  private State currentState(VmLocation vm) {
    JsonNode current = client.get(vm.path("current"));
    String status = current.path("status").asString("");
    return switch (status) {
      case "running" ->
          switch (current.path("qmpstatus").asString("")) {
            case "paused", "suspended", "prelaunch" -> State.PAUSED;
            default -> State.RUNNING;
          };
      // A VM suspended to disk reports "stopped" and holds the "suspended" lock.
      case "stopped" ->
          "suspended".equals(current.path("lock").asString("")) ? State.HIBERNATED : State.STOPPED;
      default ->
          throw new ProxmoxApiException(
              ProxmoxApiException.Kind.SERVER_ERROR,
              -1,
              "Proxmox reported unknown VM status '" + status + "'");
    };
  }

  private VmInfo waitFor(VmLocation vm, State wanted) {
    long deadline = System.nanoTime() + stateTimeout.toNanos();
    while (true) {
      State state = currentState(vm);
      if (state == wanted) {
        return info(vm, state);
      }
      if (System.nanoTime() >= deadline) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT,
            -1,
            "VM " + vm.vmid() + " is " + state + " in Proxmox, expected " + wanted);
      }
      try {
        sleeper.sleep(ProxmoxTaskPoller.DEFAULT_POLL_INTERVAL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT, -1, "Interrupted while waiting for VM " + vm.vmid());
      }
    }
  }

  private static VmInfo info(VmLocation vm, State state) {
    String vmid = String.valueOf(vm.vmid());
    return VmInfo.builder()
        .externalVmId(vmid)
        .status(state.status)
        .powerState(state.powerState)
        .ipAddresses(List.of())
        .metadata(Map.of("provider", "proxmox", "node", vm.node(), "vmid", vmid))
        .lastUpdated(Instant.now())
        .build();
  }

  private static String seconds(Duration duration) {
    return String.valueOf(duration.toSeconds());
  }

  /** The ticket endpoint needs a realm. VM creation defaults it to {@code pam} as well. */
  static Map<String, String> withRealm(Map<String, String> credentials) {
    String username = credentials == null ? null : credentials.get("username");
    if (username == null) {
      return credentials;
    }
    Map<String, String> normalized = new HashMap<>(credentials);
    String realm = normalized.remove("realm");
    if (!username.contains("@")) {
      normalized.put("realm", realm == null || realm.isBlank() ? "pam" : realm);
    }
    return normalized;
  }
}
