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

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** A worker is killed in the middle of its work, and the next one finishes it. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class WorkerTakeoverTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofMinutes(2);

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofSeconds(1));
  private SimulatedDatacenter datacenter;

  /** Goes on to the next test, because starting one takes long. */
  private static OrchestratorProcess worker;

  private OrchestratorProcess worker() {
    if (worker == null || !worker.isAlive()) {
      worker = new OrchestratorProcess(core.getEnvironment()).awaitStart();
    }
    return worker;
  }

  @AfterAll
  static void stopWorker() {
    if (worker != null) {
      worker.close();
    }
  }

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    datacenter = new SimulatedDatacenter(core, proxmox);
  }

  @AfterEach
  void stop() {
    proxmox.close();
  }

  @ParameterizedTest(name = "killed {0} {1}")
  @CsvSource({
    "before, GET /cluster/nextid",
    "before, POST /nodes/[^/]+/qemu",
    "after,  POST /nodes/[^/]+/qemu",
    "after,  GET /nodes/[^/]+/tasks/[^/]+qmcreate[^/]+/status",
    "before, POST /nodes/[^/]+/qemu/\\d+/status/start",
    "after,  POST /nodes/[^/]+/qemu/\\d+/status/start",
    "after,  GET /nodes/[^/]+/tasks/[^/]+qmstart[^/]+/status"
  })
  void aCreationEndsWithExactlyOneVm(String when, String request) {
    OrchestratorProcess doomed = worker();
    killAt(doomed, when, request);
    UUID vm = datacenter.requestVm("web");
    doomed.awaitExit();
    // Someone else may take the number that the dead worker asked for.
    if (proxmox.vmNames().isEmpty()) {
      proxmox.addForeignVm(100, "pve1", "foreign");
    }

    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker()::log);

    assertEquals(
        List.of("web"), proxmox.vmNames().stream().filter(n -> !n.equals("foreign")).toList());
    assertEquals(1, proxmox.runningVms());
    assertEquals(Set.of(), proxmox.unknownRequests());
  }

  @Test
  void aDeletionThatWasCutOffEnds() {
    OrchestratorProcess doomed = worker();
    UUID vm = datacenter.requestVm("web");
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, doomed::log);
    killAt(doomed, "after", "DELETE /nodes/[^/]+/qemu/\\d+");
    datacenter.send("VM_DELETE_COMMAND", vm);
    doomed.awaitExit();

    datacenter.awaitStatus(List.of(vm), "DELETED", PATIENCE, worker()::log);

    assertEquals(List.of(), proxmox.vmNames());
  }

  @Test
  void aFrozenWorkerThatWakesUpChangesNothing() {
    OrchestratorProcess frozen = worker();
    proxmox.onRequest(
        request -> {}, once("GET /nodes/[^/]+/tasks/[^/]+qmcreate[^/]+/status", frozen::freeze));
    UUID vm = datacenter.requestVm("web");

    try (OrchestratorProcess next = new OrchestratorProcess(core.getEnvironment())) {
      datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, next::log);
      frozen.thaw();
      Waiting.until(
          "the worker to notice",
          PATIENCE,
          () -> frozen.log().contains("is left for another attempt"),
          frozen::log);
    }

    assertEquals("ACTIVE", datacenter.status(vm));
    assertEquals(List.of("web"), proxmox.vmNames());
    assertEquals(
        1,
        db.queryForObject(
            "SELECT count(*) FROM orchestrator_queue WHERE queue_type = ?",
            Integer.class,
            EntityEventTypes.VM_CREATED));
  }

  private void killAt(OrchestratorProcess worker, String when, String request) {
    Consumer<String> nothing = r -> {};
    Consumer<String> kill = once(request, worker::kill);
    proxmox.onRequest(
        when.equals("before") ? kill : nothing, when.equals("before") ? nothing : kill);
  }

  private static Consumer<String> once(String pattern, Runnable action) {
    AtomicReference<Runnable> left = new AtomicReference<>(action);
    return request -> {
      if (request.matches(pattern)) {
        Runnable run = left.getAndSet(null);
        if (run != null) {
          run.run();
        }
      }
    };
  }
}
