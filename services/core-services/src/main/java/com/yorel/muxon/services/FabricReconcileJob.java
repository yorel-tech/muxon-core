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

import com.yorel.muxon.db.claims.SingleCopy;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Keeps managed zones the same as the nodes of their cluster, which can join and leave. */
@Component
public class FabricReconcileJob {

  private final FabricNetworkRepository networks;
  private final AfterCommitCommandSender commands;

  public FabricReconcileJob(FabricNetworkRepository networks, AfterCommitCommandSender commands) {
    this.networks = networks;
    this.commands = commands;
  }

  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.fabric.reconcile-initial-delay-ms:60000}",
      fixedDelayString = "${muxon.fabric.reconcile-interval-ms:300000}")
  @Transactional
  public void reconcileAll() {
    networks
        .findByManagedZoneTrue()
        .forEach(network -> commands.send(FabricNetworksService.command(network, true)));
  }
}
