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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.db.claims.WorkClaims;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.alerts.AlertEvaluationJob;
import com.yorel.muxon.services.alerts.AlertSettingsService;
import com.yorel.muxon.services.alerts.AlertSeverity;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionOperations;

/** Work that only one copy may do, with several copies on one PostgreSQL. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class OneCopyTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofMinutes(3);

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofSeconds(1));
  private SimulatedDatacenter datacenter;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    db.update("DELETE FROM work_claims");
    datacenter = new SimulatedDatacenter(core, proxmox);
  }

  @AfterEach
  void stop() {
    proxmox.close();
  }

  /** A copy with claims that end after 1.2 seconds without renewal. */
  private WorkClaims copy() {
    return new WorkClaims(db, TransactionOperations.withoutTransaction(), Duration.ofMillis(1200));
  }

  @Test
  void aClaimIsHeldByOneCopyUntilItIsReleased() {
    WorkClaims one = copy();
    WorkClaims other = copy();
    try (ExclusiveWork.Claim claim = one.tryClaim("work").orElseThrow()) {
      assertTrue(claim.held());
      assertTrue(other.tryClaim("work").isEmpty());
      assertTrue(other.tryClaim("other work").isPresent());
    }

    assertTrue(other.tryClaim("work").isPresent());
  }

  @Test
  void theWorkOfADeadCopyIsTakenOverAndThatOfALivingCopyIsNot() throws Exception {
    WorkClaims dead = copy();
    WorkClaims alive = copy();
    WorkClaims next = copy();
    alive.afterPropertiesSet();
    next.afterPropertiesSet();
    try {
      ExclusiveWork.Claim lost = dead.tryClaim("dead").orElseThrow();
      ExclusiveWork.Claim kept = alive.tryClaim("alive").orElseThrow();

      next.claim("dead", Duration.ofSeconds(10));
      Thread.sleep(1500);

      assertFalse(lost.held());
      assertTrue(next.tryClaim("alive").isEmpty());
      assertTrue(kept.held());
      lost.close();
      assertTrue(alive.tryClaim("dead").isEmpty(), "the late release must not free the work");
    } finally {
      alive.destroy();
      next.destroy();
    }
  }

  @Test
  void twoOrchestratorsSpreadVmsAndShareTheBuildSlotsOfTheNodes() {
    try (var one = new OrchestratorProcess(core.getEnvironment()).awaitStart();
        var other = new OrchestratorProcess(core.getEnvironment()).awaitStart()) {
      List<UUID> vms =
          IntStream.range(0, 30).mapToObj(i -> datacenter.requestVm("web-" + i)).toList();

      datacenter.awaitStatus(vms, "ACTIVE", PATIENCE, one::log);

      assertEquals(Map.of("pve1", 10L, "pve2", 10L, "pve3", 10L), proxmox.vmsPerNode());
      assertTrue(proxmox.mostCreationsAtOncePerNode() <= 4);
      assertEquals(Set.of(), proxmox.unknownRequests());
      assertTrue(one.log().contains("Creating VM") && other.log().contains("Creating VM"));
    }
  }

  @Test
  void twoCopiesOfCoreSendAnAlertOnce() throws Exception {
    List<String> received = new CopyOnWriteArrayList<>();
    HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.setExecutor(Executors.newCachedThreadPool());
    receiver.createContext(
        "/",
        exchange -> {
          received.add(new String(exchange.getRequestBody().readAllBytes()));
          pause(500); // long enough for the other copy to see the alert as not sent
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    receiver.start();
    AlertSettingsService settings = core.getBean(AlertSettingsService.class);
    settings.save(
        false,
        null,
        true,
        "http://127.0.0.1:" + receiver.getAddress().getPort() + "/",
        "key",
        AlertSeverity.WARNING);
    try (SecondCore second = new SecondCore(core.getEnvironment());
        var threads = Executors.newFixedThreadPool(2)) {
      UUID alert = UUID.randomUUID();
      db.update(
          "INSERT INTO alerts (id, alert_key, rule, severity, resource_type, resource_id, resource_name,"
              + " message, opened_at, updated_at)"
              + " VALUES (?, 'test', 'TEST', 'CRITICAL', 'NODE', ?, 'pve1', 'down', now(), now())",
          alert,
          alert);
      db.update(
          "INSERT INTO alert_notifications (id, alert_id, channel, event, status, created_at)"
              + " VALUES (?, ?, 'WEBHOOK', 'OPENED', 'PENDING', now())",
          UUID.randomUUID(),
          alert);
      List<Callable<Void>> bothSend =
          Stream.of(core.getBean(AlertEvaluationJob.class), second.bean(AlertEvaluationJob.class))
              .<Callable<Void>>map(
                  job ->
                      () -> {
                        job.send();
                        return null;
                      })
              .toList();
      for (var sent : threads.invokeAll(bothSend)) {
        sent.get();
      }
    } finally {
      settings.save(false, null, false, null, null, AlertSeverity.WARNING);
      db.update("DELETE FROM alerts");
      receiver.stop(0);
    }

    assertEquals(1, received.size());
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void aCustomizationEndsAfterItsWorkerWasKilled() {
    UUID vm = UUID.randomUUID();
    proxmox.addForeignVm(700, "pve2", "web");
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, external_id,"
            + " customization_seed_path, install)"
            + " VALUES (?, ?, 'web', '{}'::jsonb, 'ACTIVE', '700', ?, ?::jsonb)",
        vm,
        datacenter.grantId,
        "/tmp/none/" + vm + ".iso",
        "{\"answerFile\":{\"format\":\"kickstart\",\"content\":\"x\"}}");
    try (var doomed = new OrchestratorProcess(core.getEnvironment()).awaitStart()) {
      Waiting.until(
          "the first worker to watch the VM",
          PATIENCE,
          () ->
              db.queryForObject(
                      "SELECT count(*) FROM work_claims WHERE name = ?",
                      Integer.class,
                      "customization:" + vm)
                  == 1,
          doomed::log);
      doomed.kill();
    }

    try (var next = new OrchestratorProcess(core.getEnvironment()).awaitStart()) {
      proxmox.startGuestAgents();
      Waiting.until(
          "the customization to end",
          PATIENCE,
          () -> {
            datacenter.status(vm);
            return db.queryForList(
                        "SELECT customization_seed_path FROM vms WHERE id = ?", String.class, vm)
                    .getFirst()
                == null;
          },
          next::log);
    }
    assertEquals(1, proxmox.deletedVolumes().size(), "the seed with its passwords is gone");
  }
}
