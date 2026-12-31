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
import com.yorel.muxon.db.repository.EdgeVpcStateRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Repeats edge reconciliation for every VPC that uses an edge node.
 *
 * <p>It repairs what a single command cannot: an agent that was down for longer than the retries, a
 * replaced edge machine, or a gateway that was saved before the datacenter had an edge node.
 */
@Component
public class EdgeReconcileJob {

  private static final Logger logger = LoggerFactory.getLogger(EdgeReconcileJob.class);

  private final EdgeVpcStateRepository states;
  private final EdgeReconcileTriggers triggers;

  public EdgeReconcileJob(EdgeVpcStateRepository states, EdgeReconcileTriggers triggers) {
    this.states = states;
    this.triggers = triggers;
  }

  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.edge.reconcile-initial-delay-ms:60000}",
      fixedDelayString = "${muxon.edge.reconcile-interval-ms:300000}")
  public void reconcileAll() {
    var vpcIds = states.findVpcIdsToReconcile();
    vpcIds.forEach(triggers::afterChange);
    logger.debug("Requested edge reconciliation for {} VPCs", vpcIds.size());
  }
}
