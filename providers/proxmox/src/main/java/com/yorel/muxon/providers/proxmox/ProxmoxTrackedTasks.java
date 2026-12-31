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

import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Task;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskOutcome;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskResult;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/**
 * Long tasks on one VM that must not run twice for one command, also when the worker dies between
 * its request and storing the answer. The time of the node is saved before the request, so that the
 * next worker can look for a task that began after it.
 */
final class ProxmoxTrackedTasks {

  private static final String SINCE = "since";
  private static final String NODE = "node";
  private static final String TASK = "task";
  private static final int LOG_LINES = 500;

  private final ProxmoxApiClient client;
  private final ProxmoxTaskPoller poller;

  ProxmoxTrackedTasks(ProxmoxApiClient client, ProxmoxTaskPoller.Sleeper sleeper) {
    this.client = client;
    this.poller = new ProxmoxTaskPoller(client, ProxmoxTaskPoller.DEFAULT_POLL_INTERVAL, sleeper);
  }

  /** The task that an earlier attempt at the command has started for this step. */
  Optional<Task> earlier(String step, String type, int vmid) {
    if (!(CommandCheckpoint.current().state().get(step) instanceof Map<?, ?> saved)) {
      return Optional.empty();
    }
    String node = String.valueOf(saved.get(NODE));
    if (saved.get(TASK) instanceof String upid) {
      return Optional.of(new Task(node, upid));
    }
    long since = Long.parseLong(String.valueOf(saved.get(SINCE)));
    String latest = null;
    long started = since;
    for (JsonNode task :
        client.get(nodePath(node) + "/tasks?source=all&typefilter=" + type + "&vmid=" + vmid)) {
      if (task.path("starttime").asLong(0) >= started) {
        started = task.path("starttime").asLong(0);
        latest = task.path("upid").asString("");
      }
    }
    return Optional.ofNullable(latest).map(upid -> new Task(node, upid));
  }

  /** Starts the task, unless an earlier attempt has. */
  Task once(String step, String node, String type, int vmid, Supplier<JsonNode> submit) {
    return earlier(step, type, vmid).orElseGet(() -> start(step, node, submit));
  }

  Task start(String step, String node, Supplier<JsonNode> submit) {
    CommandCheckpoint checkpoint = CommandCheckpoint.current();
    long now = client.get(nodePath(node) + "/time").path("time").asLong(0);
    checkpoint.put(Map.of(step, Map.of(NODE, node, SINCE, now)));
    String upid = submit.get().asString("");
    if (upid.isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox returned no task");
    }
    checkpoint.put(Map.of(step, Map.of(NODE, node, SINCE, now, TASK, upid)));
    return new Task(node, upid);
  }

  /**
   * Waits for the task. One that ended with warnings has worked.
   *
   * @throws ProxmoxApiException with the reason from the task's log when it failed
   */
  void await(Task task, Duration timeout) {
    TaskResult result = poller.await(task.node(), task.upid(), timeout);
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
            ? "The node does not know the task"
            : ProxmoxApiClient.redact(reason(task, result.exitStatus())));
  }

  /** "job errors" says nothing; the log does. */
  private String reason(Task task, String exitStatus) {
    try {
      List<String> errors =
          log(task.node(), task.upid()).stream()
              .filter(line -> line.startsWith("ERROR: ") && !line.endsWith("job errors"))
              .toList();
      return errors.isEmpty() ? exitStatus : errors.getLast().substring("ERROR: ".length());
    } catch (ProxmoxApiException e) {
      return exitStatus;
    }
  }

  List<String> log(String node, String upid) {
    List<String> lines = new ArrayList<>();
    while (true) {
      JsonNode part =
          client.get(
              nodePath(node)
                  + "/tasks/"
                  + ProxmoxApiClient.encodeSegment(upid)
                  + "/log?start="
                  + lines.size()
                  + "&limit="
                  + LOG_LINES);
      part.forEach(line -> lines.add(line.path("t").asString("")));
      if (part.size() < LOG_LINES) {
        return lines;
      }
    }
  }

  static String nodePath(String node) {
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node);
  }
}
