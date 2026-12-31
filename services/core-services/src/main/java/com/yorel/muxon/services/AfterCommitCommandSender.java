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

import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends a command that belongs to the change in the current transaction. A queue that joins the
 * transaction stores it with the change, so that neither is there without the other.
 *
 * <p>With any other queue, the command is sent once the transaction has committed, and is lost when
 * the process dies in between. That send runs in a transaction of its own. During {@code
 * afterCommit} the finished transaction still looks active, so a queue that joins it writes a row
 * that is never committed.
 */
@Component
public class AfterCommitCommandSender {

  private final CommandQueue commandQueue;
  private final TransactionTemplate newTransaction;

  public AfterCommitCommandSender(
      CommandQueue commandQueue, PlatformTransactionManager transactionManager) {
    this.commandQueue = commandQueue;
    this.newTransaction = new TransactionTemplate(transactionManager);
    this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public void send(CommandMessage command) {
    if (commandQueue.joinsTransactions()
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      commandQueue.sendCommand(command);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            newTransaction.executeWithoutResult(status -> commandQueue.sendCommand(command));
          }
        });
  }
}
