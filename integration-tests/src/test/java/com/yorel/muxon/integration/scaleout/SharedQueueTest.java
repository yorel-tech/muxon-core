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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.spi.queue.ClaimLostException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.TaskEventMessage;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.PayloadKeys;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** What several workers may rely on when they take work from one queue in PostgreSQL. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class SharedQueueTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private CommandQueue commands;
  @Autowired private TaskEventQueue taskEvents;
  @Autowired private EntityEventQueue entityEvents;
  @Autowired private TransactionTemplate transactions;

  @BeforeEach
  void emptyQueue() {
    db.update("DELETE FROM orchestrator_queue");
  }

  @Test
  void eachCommandIsCarriedOutOnceAndInOrderForItsVm() throws Exception {
    List<UUID> vms = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    for (int i = 0; i < 60; i++) {
      send(vms.get(i % vms.size()), Map.of("number", i));
    }
    Map<UUID, List<Integer>> done = new ConcurrentHashMap<>();
    Map<UUID, AtomicInteger> running = new ConcurrentHashMap<>();
    Callable<Void> worker =
        () -> {
          while (count("status IN ('PENDING', 'PROCESSING')") > 0) {
            for (CommandMessage command : commands.pollCommands(EntityType.VM, 2)) {
              AtomicInteger atOnce =
                  running.computeIfAbsent(command.entityId(), id -> new AtomicInteger());
              assertEquals(1, atOnce.incrementAndGet(), "one command at a time for a VM");
              done.computeIfAbsent(command.entityId(), id -> new ArrayList<>())
                  .add((Integer) command.payload().get("number"));
              atOnce.decrementAndGet();
              commands.markCompleted(command);
            }
          }
          return null;
        };

    try (var workers = Executors.newFixedThreadPool(4)) {
      for (Future<Void> result : workers.invokeAll(List.of(worker, worker, worker, worker))) {
        result.get();
      }
    }

    for (int vm = 0; vm < vms.size(); vm++) {
      List<Integer> numbers = done.get(vms.get(vm));
      assertEquals(20, new HashSet<>(numbers).size());
      assertEquals(numbers.stream().sorted().toList(), numbers);
    }
    assertEquals(60, count("status = 'COMPLETED'"));
  }

  @Test
  void aSecondCommandForAVmWaitsForTheFirst() {
    UUID vm = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    UUID first = send(vm, Map.of());
    UUID second = send(vm, Map.of());
    UUID elsewhere = send(other, Map.of());

    List<CommandMessage> claimed = commands.pollCommands(EntityType.VM, 10);
    assertEquals(List.of(first, elsewhere), claimed.stream().map(CommandMessage::id).toList());
    assertTrue(commands.pollCommands(EntityType.VM, 10).isEmpty());

    commands.markFailed(claimed.get(0), "boom");
    assertEquals(second, claimOne().id());
  }

  @Test
  void aWorkerDoesNotWaitForRowsThatAnotherOneIsClaiming() throws Exception {
    UUID locked = send(UUID.randomUUID(), Map.of());
    UUID free = send(UUID.randomUUID(), Map.of());
    try (var connection = db.getDataSource().getConnection()) {
      connection.setAutoCommit(false);
      connection
          .createStatement()
          .execute("SELECT 1 FROM orchestrator_queue WHERE id = '" + locked + "' FOR UPDATE");

      assertEquals(free, assertTimeoutPreemptively(Duration.ofSeconds(5), () -> claimOne()).id());
      connection.rollback();
    }
    assertEquals(locked, claimOne().id());
  }

  @Test
  void theWorkOfADeadWorkerIsTakenOverWithWhatItSaved() {
    send(UUID.randomUUID(), Map.of());
    CommandMessage dead = claimOne();
    commands.saveCheckpoint(dead, Map.of("node", "pve1", "vmid", 101));
    assertEquals(0, commands.countExpiredClaims());
    assertEquals(0, commands.releaseExpiredClaims());

    expireClaims();
    assertEquals(1, commands.countExpiredClaims());
    assertEquals(1, commands.releaseExpiredClaims());

    CommandMessage taken = claimOne();
    assertEquals(dead.id(), taken.id());
    assertEquals(Map.of("node", "pve1", "vmid", 101), taken.checkpoint());

    assertFalse(commands.renewClaim(dead));
    assertThrows(ClaimLostException.class, () -> commands.markCompleted(dead));
    assertThrows(ClaimLostException.class, () -> commands.markFailed(dead, "late"));
    assertThrows(ClaimLostException.class, () -> commands.saveCheckpoint(dead, Map.of()));
    assertThrows(ClaimLostException.class, () -> commands.completeWithPayload(dead, Map.of()));
    commands.markCompleted(taken);
    assertEquals(1, count("status = 'COMPLETED' AND checkpoint IS NULL AND claim_id IS NULL"));
  }

  @Test
  void aRenewedClaimDoesNotExpire() {
    send(UUID.randomUUID(), Map.of());
    CommandMessage command = claimOne();
    expireClaims();

    assertTrue(commands.renewClaim(command));

    assertEquals(0, commands.releaseExpiredClaims());
    commands.markCompleted(command);
    assertFalse(commands.renewClaim(command));
  }

  @Test
  void aCommandGivenBackIsAvailableAtOnce() {
    UUID id = send(UUID.randomUUID(), Map.of());

    commands.releaseClaim(claimOne());

    assertEquals(id, claimOne().id());
  }

  @Test
  void aCommandCanEndWithAnAnswer() {
    UUID id = send(UUID.randomUUID(), Map.of("question", 1));

    commands.completeWithPayload(claimOne(), Map.of("answer", 2));

    assertEquals(
        "2",
        db.queryForObject(
            "SELECT payload ->> 'answer' FROM orchestrator_queue WHERE id = ?"
                + " AND status = 'COMPLETED'",
            String.class,
            id));
  }

  @Test
  void anAnswerInsideALongerTransactionEndsTheCommand() {
    UUID id = send(UUID.randomUUID(), Map.of("question", 1));
    CommandMessage command = claimOne();

    // A long and a UUID come back from JSON as other types.
    transactions.executeWithoutResult(
        tx -> commands.completeWithPayload(command, Map.of("bytes", 5L, "vm", UUID.randomUUID())));

    assertEquals(
        1,
        db.queryForObject(
            "SELECT count(*) FROM orchestrator_queue WHERE id = ? AND status = 'COMPLETED'"
                + " AND claim_id IS NULL AND payload ->> 'bytes' = '5'",
            Integer.class,
            id));
  }

  @Test
  void eventsOfAWorkerThatLostItsClaimAreNotStored() {
    UUID vm = UUID.randomUUID();
    send(vm, Map.of());
    CommandMessage command = claimOne();
    expireClaims();
    commands.releaseExpiredClaims();

    assertThrows(
        ClaimLostException.class,
        () ->
            transactions.executeWithoutResult(
                status -> {
                  entityEvents.publishEntityEvent(
                      EntityType.VM, vm, "VM_CREATED", command.id(), Map.of());
                  commands.markCompleted(command);
                }));

    assertTrue(entityEvents.pollEntityEvents(10).isEmpty());
  }

  @Test
  void eventsOfOneResourceAndOfOneJobAreHandledInOrder() {
    UUID vm = UUID.randomUUID();
    entityEvents.publishEntityEvent(EntityType.VM, vm, "VM_CREATED", null, Map.of());
    entityEvents.publishEntityEvent(EntityType.VM, vm, "VM_STARTED", null, Map.of());
    EntityEventMessage created = one(entityEvents.pollEntityEvents(10));
    assertEquals("VM_CREATED", created.eventType());
    assertTrue(entityEvents.pollEntityEvents(10).isEmpty());
    entityEvents.markProcessed(created);
    assertEquals("VM_STARTED", one(entityEvents.pollEntityEvents(10)).eventType());

    // A retry is another task of the same job.
    Map<String, Object> job = Map.of(PayloadKeys.JOB_ID, UUID.randomUUID().toString());
    taskEvents.publishTaskEvent(UUID.randomUUID(), "STARTED", job);
    taskEvents.publishTaskEvent(UUID.randomUUID(), "COMPLETED", job);
    TaskEventMessage started = one(taskEvents.pollTaskEvents(10));
    assertEquals("STARTED", started.eventType());
    assertTrue(taskEvents.pollTaskEvents(10).isEmpty());
    taskEvents.markFailed(started, "boom");
    assertEquals("COMPLETED", one(taskEvents.pollTaskEvents(10)).eventType());
  }

  private UUID send(UUID vm, Map<String, Object> payload) {
    return commands.sendCommand(
        CommandMessage.builder()
            .queueType("VM_START_COMMAND")
            .entityType(EntityType.VM)
            .entityId(vm)
            .payload(payload)
            .source("test")
            .actorType("USER")
            .build());
  }

  private CommandMessage claimOne() {
    return one(commands.pollCommands(EntityType.VM, 1));
  }

  private static <T> T one(List<T> items) {
    assertEquals(1, items.size());
    return items.get(0);
  }

  private void expireClaims() {
    db.update(
        "UPDATE orchestrator_queue SET claimed_until = now() - interval '1 second'"
            + " WHERE status = 'PROCESSING'");
  }

  private int count(String condition) {
    return db.queryForObject(
        "SELECT count(*) FROM orchestrator_queue WHERE " + condition, Integer.class);
  }
}
