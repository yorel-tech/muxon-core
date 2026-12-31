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

import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskOutcome;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskResult;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Creates and deletes the VMs of a Proxmox cluster so that both can be repeated after a worker died
 * at any point. A creation saves the node and the VM number before its request and the Proxmox task
 * after it. The VM carries Muxon's own ID in its notes, because a number alone does not prove whose
 * VM it is: someone may have taken it in the meantime.
 */
final class ProxmoxVmBuild {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxVmBuild.class);

  /** Creating includes copying the disk images, which can be large. */
  private static final Duration CREATE_TIMEOUT = Duration.ofHours(4);

  private static final Duration TASK_TIMEOUT = Duration.ofMinutes(5);
  private static final Duration DELETE_TIMEOUT = Duration.ofMinutes(30);

  private static final String NODE = "createNode";
  private static final String VMID = "createVmid";
  private static final String CREATE_TASK = "createTask";
  private static final String DELETING = "deleting";

  record Built(String node, int vmid) {}

  /** Sends the create request and returns the ID of its task. */
  interface CreateRequest {
    String send(int vmid) throws Exception;
  }

  private final ProxmoxApiClient client;
  private final ProxmoxTaskPoller tasks;

  ProxmoxVmBuild(ProxmoxApiClient client, ProxmoxTaskPoller.Sleeper sleeper) {
    this.client = client;
    this.tasks = new ProxmoxTaskPoller(client, ProxmoxTaskPoller.DEFAULT_POLL_INTERVAL, sleeper);
  }

  static ProxmoxVmBuild connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmBuild(
        new ProxmoxApiClient(endpoint, ProxmoxVmPowerControl.withRealm(credentials)),
        duration -> Thread.sleep(duration.toMillis()));
  }

  /** The line in the notes of a Proxmox VM that says which VM of Muxon it is. */
  static String ownerNote(UUID vmId) {
    return "muxon-vm-id: " + vmId;
  }

  /** Creates a VM and waits until it is complete. It is not started. */
  Built create(
      String cluster,
      String node,
      Set<Integer> held,
      ProxmoxVmidClaim.NextId nextId,
      CreateRequest request)
      throws Exception {
    CommandCheckpoint checkpoint = CommandCheckpoint.current();
    ProxmoxVmidClaim.Claimed<String> claimed =
        ProxmoxVmidClaim.claim(
            cluster,
            held,
            nextId,
            vmid -> {
              checkpoint.put(Map.of(NODE, node, VMID, vmid, CREATE_TASK, ""));
              String task = request.send(vmid);
              checkpoint.put(Map.of(CREATE_TASK, task));
              return task;
            });
    Built built = new Built(node, claimed.vmid());
    logger.info("Creating Proxmox VM {} on node {}", built.vmid(), node);
    TaskResult result = tasks.await(node, claimed.result(), CREATE_TIMEOUT);
    if (!result.succeededOrWarned()) {
      throw failed("create", result);
    }
    return built;
  }

  /**
   * The complete VM of an earlier attempt at this creation, if there is one. What an attempt left
   * behind when its task failed is deleted.
   *
   * @throws ProxmoxApiException when Proxmox does not say what became of the earlier attempt
   */
  Optional<Built> earlier(UUID vmId) {
    Map<String, Object> state = CommandCheckpoint.current().state();
    if (!(state.get(VMID) instanceof Number number)) {
      return Optional.empty();
    }
    int vmid = number.intValue();
    String node = String.valueOf(state.get(NODE));
    try {
      return earlier(vmId, node, vmid, String.valueOf(state.getOrDefault(CREATE_TASK, "")));
    } catch (ProxmoxApiException e) {
      throw new ProxmoxApiException(
          e.kind(),
          e.httpStatus(),
          "An earlier attempt may have created VM "
              + vmid
              + " on node "
              + node
              + ", and Proxmox does not say whether it is complete. Check that VM in Proxmox. ("
              + e.getMessage()
              + ")",
          e);
    }
  }

  private Optional<Built> earlier(UUID vmId, String node, int vmid, String savedTask) {
    String task = savedTask.isEmpty() ? latestCreateTask(node, vmid) : savedTask;
    // Until the task ends, the VM has no notes that could be read.
    TaskResult result = task.isEmpty() ? null : tasks.await(node, task, CREATE_TIMEOUT);
    Optional<String> currentNode = ProxmoxVmLocator.find(client, vmid);
    if (currentNode.isEmpty()) {
      logger.info("An earlier attempt left no VM {}; starting again", vmid);
      return Optional.empty();
    }
    String description =
        client.get(vmPath(currentNode.get(), vmid) + "/config").path("description").asString("");
    if (description.lines().noneMatch(line -> line.strip().equals(ownerNote(vmId)))) {
      logger.warn("VM {} is not the one of an earlier attempt and is left alone", vmid);
      return Optional.empty();
    }
    if (result != null && result.succeededOrWarned()) {
      logger.info("Continuing with VM {} of an earlier attempt", vmid);
      return Optional.of(new Built(currentNode.get(), vmid));
    }
    if (result == null || result.outcome() != TaskOutcome.FAILED) {
      throw failed("create", result);
    }
    logger.warn("The earlier creation of VM {} failed; deleting what it left", vmid);
    destroy(currentNode.get(), vmid);
    return Optional.empty();
  }

  /** The worker may have died after its request and before it could save the task. */
  private String latestCreateTask(String node, int vmid) {
    String latest = "";
    long started = -1;
    for (JsonNode task :
        client.get(
            "/nodes/"
                + ProxmoxApiClient.encodeSegment(node)
                + "/tasks?source=all&typefilter=qmcreate&vmid="
                + vmid)) {
      if (task.path("starttime").asLong(0) > started) {
        started = task.path("starttime").asLong(0);
        latest = task.path("upid").asString("");
      }
    }
    return latest;
  }

  /** Whether an earlier attempt at this command already began to delete the VM. */
  static boolean deletionBegan() {
    return CommandCheckpoint.current().state().containsKey(DELETING);
  }

  /** Waits for what an earlier attempt at this command has started. */
  void awaitEarlierTask() {
    tasks.awaitEarlier(DELETE_TIMEOUT);
  }

  /** The VM's node, or nothing when it is not on the cluster. */
  Optional<String> find(int vmid) {
    return ProxmoxVmLocator.find(client, vmid);
  }

  /** Powers the VM off. */
  void powerOff(String node, int vmid) {
    String vm = vmPath(node, vmid);
    if ("running".equals(client.get(vm + "/status/current").path("status").asString(""))) {
      tasks.awaitOrThrow(
          node, client.postForm(vm + "/status/stop", Map.of()).asString(""), TASK_TIMEOUT);
    }
  }

  void delete(String node, int vmid) {
    CommandCheckpoint.current().put(Map.of(DELETING, vmid));
    destroy(node, vmid);
  }

  private void destroy(String node, int vmid) {
    TaskResult result =
        tasks.await(node, client.delete(vmPath(node, vmid)).asString(""), DELETE_TIMEOUT);
    if (!result.succeededOrWarned()) {
      throw failed("delete", result);
    }
  }

  private static ProxmoxApiException failed(String action, TaskResult result) {
    if (result != null && result.outcome() == TaskOutcome.TIMEOUT) {
      return new ProxmoxApiException(
          ProxmoxApiException.Kind.TIMEOUT, -1, "The " + action + " task is still running");
    }
    return new ProxmoxApiException(
        ProxmoxApiException.Kind.SERVER_ERROR,
        -1,
        result == null || result.outcome() == TaskOutcome.TASK_LOST
            ? "The node does not know the " + action + " task"
            : ProxmoxApiClient.redact(result.exitStatus()));
  }

  private static String vmPath(String node, int vmid) {
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid;
  }
}
