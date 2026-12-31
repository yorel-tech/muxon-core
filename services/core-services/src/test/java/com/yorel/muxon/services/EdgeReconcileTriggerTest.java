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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** Commands leave after the commit, in a transaction that is itself committed. */
class EdgeReconcileTriggerTest {

  private final Transactions transactions = new Transactions();
  private final TransactionTemplate transaction = new TransactionTemplate(transactions);
  private final CommandQueue queue = mock(CommandQueue.class);
  private final List<UUID> sent = new ArrayList<>();
  private final EdgeReconcileTrigger trigger =
      new EdgeReconcileTrigger(new AfterCommitCommandSender(queue, transactions));

  @BeforeEach
  void setUp() {
    doAnswer(
            call -> {
              transactions.log.add("send");
              sent.add(((CommandMessage) call.getArgument(0)).entityId());
              return UUID.randomUUID();
            })
        .when(queue)
        .sendCommand(any());
  }

  @Test
  void severalChangesToOneVpcSendOneCommandAfterTheCommit() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    transaction.executeWithoutResult(
        status -> {
          trigger.afterChange(first);
          trigger.afterChange(second);
          trigger.afterChange(first);
          assertEquals(List.of(), sent);
        });
    assertEquals(List.of(first, second), sent);
    assertEquals(
        List.of("begin", "commit", "begin", "send", "commit", "begin", "send", "commit"),
        transactions.log);
  }

  @Test
  void aQueueInTheDatabaseGetsTheCommandInTheSameTransaction() {
    when(queue.joinsTransactions()).thenReturn(true);

    transaction.executeWithoutResult(status -> trigger.afterChange(UUID.randomUUID()));

    assertEquals(List.of("begin", "send", "commit"), transactions.log);
  }

  @Test
  void theNextTransactionSendsAgain() {
    UUID vpcId = UUID.randomUUID();
    transaction.executeWithoutResult(status -> trigger.afterChange(vpcId));
    transaction.executeWithoutResult(status -> trigger.afterChange(vpcId));
    assertEquals(List.of(vpcId, vpcId), sent);
  }

  @Test
  void aRollbackSendsNothing() {
    transaction.executeWithoutResult(
        status -> {
          trigger.afterChange(UUID.randomUUID());
          status.setRollbackOnly();
        });
    assertEquals(List.of(), sent);
  }

  private static final class Transactions extends AbstractPlatformTransactionManager {
    private final List<String> log = new ArrayList<>();
    private boolean active;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
      return active;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      active = true;
      log.add("begin");
    }

    @Override
    protected Object doSuspend(Object transaction) {
      active = false;
      return "suspended";
    }

    @Override
    protected void doResume(Object transaction, Object suspended) {
      active = true;
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      log.add("commit");
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      log.add("rollback");
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
      active = false;
    }
  }
}
