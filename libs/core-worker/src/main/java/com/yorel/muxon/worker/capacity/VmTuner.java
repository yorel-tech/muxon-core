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
package com.yorel.muxon.worker.capacity;

import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmToTune;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import jakarta.annotation.PreDestroy;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Tells the hypervisor what was guaranteed to each VM, as a CPU weight and a minimum of memory. It
 * compares what is wanted with what was set last, so it follows a new VM, a resize and a change of
 * a guarantee alike, and tries again what failed. Without guarantees it does nothing.
 */
@Component
public class VmTuner {

  private static final Logger log = LoggerFactory.getLogger(VmTuner.class);
  private static final long TIMEOUT_SECONDS = 60;

  private final PlacementStore store;
  private final TenantAwareVmProviderRegistry providers;
  private final ExclusiveWork work;
  private final AtomicBoolean running = new AtomicBoolean();
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("vm-tuning").factory());

  public VmTuner(
      PlacementStore store, TenantAwareVmProviderRegistry providers, ExclusiveWork work) {
    this.store = store;
    this.providers = providers;
    this.work = work;
  }

  /** Does not hold up the other scheduled work while a hypervisor is slow. */
  @Scheduled(
      initialDelayString = "${muxon.capacity.tuning-interval-ms:30000}",
      fixedDelayString = "${muxon.capacity.tuning-interval-ms:30000}")
  public void start() {
    if (running.compareAndSet(false, true)) {
      executor.execute(
          () -> {
            try {
              run();
            } catch (RuntimeException e) {
              log.warn("Guarantees could not be passed to the hypervisor: {}", e.getMessage(), e);
            } finally {
              running.set(false);
            }
          });
    }
  }

  /** Brings every VM up to date once. */
  public void run() {
    work.runIfFree("vm-tuning", this::tuneAll);
  }

  private void tuneAll() {
    // The VMs of a server that does not answer would all wait for it.
    Set<UUID> failing = new HashSet<>();
    for (VmToTune vm : store.vmsToTune()) {
      if (vm.nodeId() != null && failing.contains(vm.nodeId())) {
        continue;
      }
      String error = tune(vm);
      if (error == null) {
        store.tuned(vm);
      } else {
        log.warn("VM {} did not get its guarantee on the hypervisor: {}", vm.name(), error);
        failing.add(vm.nodeId());
      }
    }
  }

  /** Returns what went wrong, or null. */
  private String tune(VmToTune vm) {
    try {
      VmProvider provider = providers.resolveProviderForTenantDatacenter(vm.grantId()).orElse(null);
      if (provider == null) {
        return "no provider available";
      }
      VmOperationResult result =
          provider
              .tuneVm(vm.id(), vm.externalId(), vm.wanted())
              .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      return result.resultType() == VmOperationResult.ResultType.SUCCESS
          ? null
          : Objects.toString(result.message(), "unknown error");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "interrupted";
    } catch (Exception e) {
      return String.valueOf(e.getMessage());
    }
  }

  @PreDestroy
  void stop() {
    executor.shutdownNow();
  }
}
