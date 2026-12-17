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

import java.time.Duration;
import tools.jackson.databind.JsonNode;

/**
 * Waits on Proxmox task UPIDs ({@code GET /nodes/{node}/tasks/{upid}/status}) with an overall
 * deadline and classifies the terminal state.
 *
 * <p>Outcome semantics for the orchestration layer:
 *
 * <ul>
 *   <li>{@code SUCCESS} — task stopped with {@code OK}; safe to proceed.
 *   <li>{@code FAILED} — task stopped with a non-OK exit status; the redacted exit status is
 *       preserved for the {@code network_operation} row.
 *   <li>{@code TASK_LOST} — the status endpoint 404s: the node forgot the task (restart, retention
 *       expiry). Callers must re-observe desired-vs-actual state, never assume success.
 *   <li>{@code TIMEOUT} — deadline elapsed while still running; the task may still complete
 *       server-side, so callers must reconcile rather than blindly retry.
 * </ul>
 */
public final class ProxmoxTaskPoller {

  /** Terminal classification of an awaited UPID. */
  public enum TaskOutcome {
    SUCCESS,
    FAILED,
    TASK_LOST,
    TIMEOUT
  }

  /** Await result: outcome plus the raw exit status (null unless the task stopped). */
  public record TaskResult(TaskOutcome outcome, String exitStatus) {
    public boolean succeeded() {
      return outcome == TaskOutcome.SUCCESS;
    }
  }

  public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(2);

  private final ProxmoxApiClient client;
  private final Duration pollInterval;
  private final Sleeper sleeper;

  /** Sleep indirection so tests can await deterministically without real waiting. */
  public interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  public ProxmoxTaskPoller(ProxmoxApiClient client) {
    this(client, DEFAULT_POLL_INTERVAL, duration -> Thread.sleep(duration.toMillis()));
  }

  public ProxmoxTaskPoller(ProxmoxApiClient client, Duration pollInterval, Sleeper sleeper) {
    if (client == null) {
      throw new IllegalArgumentException("ProxmoxApiClient is required");
    }
    if (pollInterval == null || pollInterval.isNegative() || pollInterval.isZero()) {
      throw new IllegalArgumentException("pollInterval must be positive");
    }
    if (sleeper == null) {
      throw new IllegalArgumentException("Sleeper is required");
    }
    this.client = client;
    this.pollInterval = pollInterval;
    this.sleeper = sleeper;
  }

  /**
   * Blocks until the task reaches a terminal state or {@code timeout} elapses.
   *
   * @throws IllegalArgumentException when node or UPID is blank
   * @throws ProxmoxApiException on transport failures or task failure only when callers opt in via
   *     {@link #awaitOrThrow}; this method itself returns {@link TaskResult} for FAILED
   */
  public TaskResult await(String node, String upid, Duration timeout) {
    requireNonBlank(node, "node");
    requireNonBlank(upid, "upid");
    if (timeout == null || timeout.isNegative() || timeout.isZero()) {
      throw new IllegalArgumentException("timeout must be positive");
    }
    String path =
        "/nodes/"
            + ProxmoxApiClient.encodeSegment(node)
            + "/tasks/"
            + ProxmoxApiClient.encodeSegment(upid)
            + "/status";
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    while (true) {
      JsonNode status;
      try {
        status = client.get(path);
      } catch (ProxmoxApiException e) {
        if (e.kind() == ProxmoxApiException.Kind.NOT_FOUND) {
          return new TaskResult(TaskOutcome.TASK_LOST, null);
        }
        throw e;
      }
      if ("stopped".equalsIgnoreCase(status.path("status").asText())) {
        String exitStatus = status.path("exitstatus").asText(null);
        if ("OK".equalsIgnoreCase(exitStatus)) {
          return new TaskResult(TaskOutcome.SUCCESS, exitStatus);
        }
        return new TaskResult(TaskOutcome.FAILED, exitStatus);
      }
      if (System.nanoTime() >= deadlineNanos) {
        return new TaskResult(TaskOutcome.TIMEOUT, null);
      }
      try {
        sleeper.sleep(pollInterval);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return new TaskResult(TaskOutcome.TIMEOUT, null);
      }
    }
  }

  /**
   * Awaits and throws a non-retryable {@link ProxmoxApiException} on FAILED/TASK_LOST, retryable on
   * TIMEOUT, so orchestration workers can fail the owning {@code network_operation} row with one
   * call.
   */
  public String awaitOrThrow(String node, String upid, Duration timeout) {
    TaskResult result = await(node, upid, timeout);
    return switch (result.outcome()) {
      case SUCCESS -> result.exitStatus();
      case FAILED ->
          throw new ProxmoxApiException(
              ProxmoxApiException.Kind.SERVER_ERROR,
              -1,
              "Proxmox task " + upid + " failed: " + ProxmoxApiClient.redact(result.exitStatus()));
      case TASK_LOST ->
          throw new ProxmoxApiException(
              ProxmoxApiException.Kind.SERVER_ERROR,
              -1,
              "Proxmox task "
                  + upid
                  + " unknown to node "
                  + node
                  + "; re-observe state before retrying");
      case TIMEOUT ->
          throw new ProxmoxApiException(
              ProxmoxApiException.Kind.TIMEOUT,
              -1,
              "Proxmox task " + upid + " still running after deadline; reconcile before retrying");
    };
  }

  private static void requireNonBlank(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Proxmox " + field + " is required");
    }
  }
}
