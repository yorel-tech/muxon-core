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
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.providers.network.NetworkReconcileRunner;
import com.yorel.muxon.providers.network.NetworkReconcileScheduler;
import com.yorel.muxon.providers.network.NetworkReconcileScheduler.Trigger;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Startup, periodic, post-inventory, and on-demand provider reconciliation. A provider that is
 * already reconciling is left for the in-flight run.
 */
@Component
public class NetworkReconcileJob implements ApplicationRunner {

  private final NetworkReconcileScheduler scheduler;

  public NetworkReconcileJob(ExclusiveWork work) {
    this.scheduler = new NetworkReconcileScheduler(work);
  }

  @Autowired(required = false)
  private NetworkReconcileRunner runner;

  @Autowired(required = false)
  private ProviderRepository providers;

  @Override
  public void run(ApplicationArguments args) {
    if (runner == null) {
      return;
    }
    dispatch(Trigger.STARTUP, activeProviders());
  }

  @SingleCopy
  @Scheduled(fixedDelayString = "${muxon.network.reconcile-interval-ms:300000}")
  public void periodic() {
    if (runner == null) {
      return;
    }
    dispatch(Trigger.PERIODIC, activeProviders());
  }

  public void afterInventory(UUID providerId) {
    dispatch(Trigger.POST_INVENTORY, List.of(providerId));
  }

  public boolean onDemand(UUID providerId) {
    return dispatch(Trigger.ON_DEMAND, List.of(providerId));
  }

  private boolean dispatch(Trigger trigger, List<UUID> providerIds) {
    if (runner == null || providerIds == null || providerIds.isEmpty()) {
      return false;
    }
    boolean started = false;
    for (UUID providerId : providerIds) {
      boolean ran = scheduler.run(providerId, trigger, () -> runner.reconcile(providerId, trigger));
      started = ran || started;
    }
    return started;
  }

  private List<UUID> activeProviders() {
    if (providers == null) {
      return List.of();
    }
    List<ProviderEntity> active = providers.findByStatus("ACTIVE");
    if (active == null) {
      return List.of();
    }
    return active.stream().map(ProviderEntity::getId).toList();
  }
}
