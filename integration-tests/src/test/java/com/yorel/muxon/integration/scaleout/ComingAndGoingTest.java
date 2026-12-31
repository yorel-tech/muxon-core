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
package com.yorel.muxon.integration.scaleout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.grpc.client.GrpcChannelFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Copies that are stopped on purpose, and a database server that goes away for a while. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class ComingAndGoingTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofMinutes(3);

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private GrpcChannelFactory channels;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofSeconds(1));
  private SimulatedDatacenter datacenter;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    datacenter = new SimulatedDatacenter(core, proxmox);
  }

  @AfterEach
  void stop() {
    proxmox.close();
  }

  private List<UUID> requestVms(int count) {
    return IntStream.range(0, count).mapToObj(i -> datacenter.requestVm("web-" + i)).toList();
  }

  @Test
  void anOrchestratorThatIsStoppedHandsItsQueueOver() {
    // So long that nothing in this test is taken over because a claim ended.
    String timeout = "muxon.worker.claim-timeout-seconds=600";
    try (var stopped = new OrchestratorProcess(core.getEnvironment(), timeout).awaitStart()) {
      List<UUID> vms = requestVms(20);
      Waiting.until(
          "the first VMs", PATIENCE, () -> !proxmox.vmNames().isEmpty(), () -> stopped.log());
      try (var next = new OrchestratorProcess(core.getEnvironment(), timeout)) {
        stopped.stop();
        stopped.awaitExit();
        assertFalse(stopped.log().contains("left for another attempt"), stopped::log);

        datacenter.awaitStatus(vms, "ACTIVE", PATIENCE, next::log);
      }
    }

    assertEquals(20, proxmox.vmNames().size());
    assertEquals(20, proxmox.runningVms());
  }

  @Test
  void theServicesRecoverWhenTheDatabaseServerWasAwayFor90Seconds() throws Exception {
    try (var orchestrator = new OrchestratorProcess(core.getEnvironment()).awaitStart();
        var second = new SecondCore(core.getEnvironment())) {
      ManagedChannel channel = channels.createChannel("127.0.0.1:" + orchestrator.port());
      try {
        awaitReady(channel, second, true);
        List<UUID> vms = requestVms(12);
        Waiting.until(
            "the first VMs", PATIENCE, () -> !proxmox.vmNames().isEmpty(), orchestrator::log);

        long paused = System.nanoTime();
        pauseDatabase();
        try {
          awaitReady(channel, second, false);
          Thread.sleep(
              Math.max(0, 90_000 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - paused)));
        } finally {
          resumeDatabase();
        }

        awaitReady(channel, second, true);
        datacenter.awaitStatus(vms, "ACTIVE", PATIENCE, orchestrator::log);
      } finally {
        channel.shutdownNow();
      }
    }

    assertEquals(12, proxmox.vmNames().size());
    assertEquals(12, proxmox.runningVms());
  }

  private static void awaitReady(ManagedChannel orchestrator, SecondCore core, boolean ready) {
    Waiting.until(
        "the services to be " + (ready ? "ready" : "not ready"),
        Duration.ofSeconds(80),
        () -> serves(orchestrator) == ready && isReady(core) == ready,
        () -> "orchestrator " + serves(orchestrator) + ", Core " + isReady(core));
  }

  private static boolean serves(ManagedChannel orchestrator) {
    try {
      return HealthGrpc.newBlockingStub(orchestrator)
              .withDeadlineAfter(3, TimeUnit.SECONDS)
              .check(HealthCheckRequest.getDefaultInstance())
              .getStatus()
          == ServingStatus.SERVING;
    } catch (StatusRuntimeException e) {
      return false;
    }
  }

  private static boolean isReady(SecondCore core) {
    try (HttpClient http = HttpClient.newHttpClient()) {
      URI uri = URI.create("http://127.0.0.1:" + core.port() + "/actuator/health/readiness");
      return http.send(
                  HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).build(),
                  BodyHandlers.discarding())
              .statusCode()
          == 200;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
