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
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Coalesces the VPC mutations of one transaction into one edge-reconcile command per VPC. */
@Service
public class EdgeReconcileTrigger implements EdgeReconcileTriggers {

  private final AfterCommitCommandSender sender;

  public EdgeReconcileTrigger(AfterCommitCommandSender sender) {
    this.sender = sender;
  }

  @Override
  public void afterChange(UUID vpcId) {
    if (vpcId != null && firstInTransaction(vpcId)) {
      sender.send(EdgeReconcileQueue.command(vpcId));
    }
  }

  /**
   * The memory lasts for one transaction only. If it were shared, a change that commits while
   * another transaction is sending its command could be left out of both.
   */
  @SuppressWarnings("unchecked")
  private boolean firstInTransaction(UUID vpcId) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return true;
    }
    Set<UUID> known = (Set<UUID>) TransactionSynchronizationManager.getResource(this);
    if (known == null) {
      Set<UUID> created = new HashSet<>();
      known = created;
      TransactionSynchronizationManager.bindResource(this, created);
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void suspend() {
              TransactionSynchronizationManager.unbindResource(EdgeReconcileTrigger.this);
            }

            @Override
            public void resume() {
              TransactionSynchronizationManager.bindResource(EdgeReconcileTrigger.this, created);
            }

            @Override
            public void afterCompletion(int status) {
              TransactionSynchronizationManager.unbindResourceIfPossible(EdgeReconcileTrigger.this);
            }
          });
    }
    return known.add(vpcId);
  }
}
