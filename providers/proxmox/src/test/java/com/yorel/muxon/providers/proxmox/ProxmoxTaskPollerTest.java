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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskOutcome;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.TaskResult;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxTaskPollerTest {

  private static final String UPID = "UPID:pve1:00000001:2f3a4b5c:sdnapply::root@pam:";

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxTaskPoller poller(AtomicInteger sleeps) {
    return new ProxmoxTaskPoller(
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")),
        Duration.ofMillis(1),
        duration -> sleeps.incrementAndGet());
  }

  private String statusPath() {
    return "/api2/json/nodes/pve1/tasks/" + ProxmoxApiClient.encodeSegment(UPID) + "/status";
  }

  @Test
  void successAfterRunningPolls() {
    server.enqueue("GET", statusPath(), 200, "{\"data\":{\"status\":\"running\"}}");
    server.enqueue("GET", statusPath(), 200, "{\"data\":{\"status\":\"running\"}}");
    server.enqueue(
        "GET", statusPath(), 200, "{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"OK\"}}");
    AtomicInteger sleeps = new AtomicInteger();

    TaskResult result = poller(sleeps).await("pve1", UPID, Duration.ofMinutes(1));

    assertEquals(TaskOutcome.SUCCESS, result.outcome());
    assertEquals("OK", result.exitStatus());
    assertTrue(result.succeeded());
    assertEquals(2, sleeps.get());
    // UPIDs contain colons and must travel as one encoded segment.
    assertTrue(server.lastRequest("GET", statusPath()).rawPath().contains("%3A"));
  }

  @Test
  void failedTaskPreservesExitStatus() {
    String stopped =
        "{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"unable to apply: zone down\"}}";
    server.enqueue("GET", statusPath(), 200, stopped);
    server.enqueue("GET", statusPath(), 200, stopped);
    AtomicInteger sleeps = new AtomicInteger();

    TaskResult result = poller(sleeps).await("pve1", UPID, Duration.ofMinutes(1));

    assertEquals(TaskOutcome.FAILED, result.outcome());
    assertTrue(result.exitStatus().contains("zone down"));
    ProxmoxApiException thrown =
        assertThrows(
            ProxmoxApiException.class,
            () -> poller(sleeps).awaitOrThrow("pve1", UPID, Duration.ofMinutes(1)));
    assertTrue(thrown.getMessage().contains("zone down"));
  }

  @Test
  void unknownTaskIsLostNeverAssumedSuccessful() {
    server.enqueue("GET", statusPath(), 404, "{\"errors\":{}}");
    server.enqueue("GET", statusPath(), 404, "{\"errors\":{}}");
    AtomicInteger sleeps = new AtomicInteger();

    TaskResult result = poller(sleeps).await("pve1", UPID, Duration.ofMinutes(1));

    assertEquals(TaskOutcome.TASK_LOST, result.outcome());
    assertEquals(0, sleeps.get());
    assertThrows(
        ProxmoxApiException.class,
        () -> poller(sleeps).awaitOrThrow("pve1", UPID, Duration.ofMinutes(1)));
  }

  @Test
  void deadlineExpiryYieldsTimeout() {
    server.enqueue("GET", statusPath(), 200, "{\"data\":{\"status\":\"running\"}}");
    server.enqueue("GET", statusPath(), 200, "{\"data\":{\"status\":\"running\"}}");
    AtomicInteger sleeps = new AtomicInteger();

    TaskResult result = poller(sleeps).await("pve1", UPID, Duration.ofNanos(1));

    assertEquals(TaskOutcome.TIMEOUT, result.outcome());
    ProxmoxApiException thrown =
        assertThrows(
            ProxmoxApiException.class,
            () -> poller(sleeps).awaitOrThrow("pve1", UPID, Duration.ofNanos(1)));
    assertTrue(thrown.retryable());
  }

  @Test
  void invalidArgumentsRejected() {
    AtomicInteger sleeps = new AtomicInteger();
    assertThrows(
        IllegalArgumentException.class,
        () -> poller(sleeps).await("  ", UPID, Duration.ofSeconds(1)));
    assertThrows(
        IllegalArgumentException.class, () -> poller(sleeps).await("pve1", UPID, Duration.ZERO));
  }
}
