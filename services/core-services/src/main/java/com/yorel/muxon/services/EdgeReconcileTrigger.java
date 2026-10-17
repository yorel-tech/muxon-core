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

import com.yorel.muxon.providers.network.EdgeReconcileQueue;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Coalesces VPC mutations into one edge-reconcile command per transaction. */
@Service
public class EdgeReconcileTrigger implements EdgeReconcileTriggers {

  @Autowired private CommandQueue commandQueue;

  private final EdgeReconcileQueue pending = new EdgeReconcileQueue();

  @Override
  public void afterChange(UUID vpcId) {
    if (vpcId == null || !pending.offer(vpcId)) {
      return;
    }
    CommandMessage command = EdgeReconcileQueue.command(vpcId);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              try {
                commandQueue.sendCommand(command);
              } finally {
                pending.complete(vpcId);
              }
            }

            @Override
            public void afterCompletion(int status) {
              if (status != TransactionSynchronization.STATUS_COMMITTED) {
                pending.complete(vpcId);
              }
            }
          });
    } else {
      try {
        commandQueue.sendCommand(command);
      } finally {
        pending.complete(vpcId);
      }
    }
  }
}
