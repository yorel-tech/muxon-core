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
package com.yorel.muxon.worker.marks;

import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmToMark;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Says on the hypervisor that Muxon manages a VM, once for each VM that Muxon created, also those
 * from before this existed. Whoever takes the note away later may do so.
 */
@Component
public class VmMarker {

  private static final Logger log = LoggerFactory.getLogger(VmMarker.class);
  private static final long TIMEOUT_SECONDS = 60;
  private static final int BATCH = 200;
  private static final Duration RETRY = Duration.ofHours(1);

  private final PlacementStore store;
  private final TenantAwareVmProviderRegistry providers;
  private final ExclusiveWork work;
  private final Map<UUID, Instant> failed = new ConcurrentHashMap<>();
  private final AtomicBoolean running = new AtomicBoolean();
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("vm-marks").factory());

  public VmMarker(
      PlacementStore store, TenantAwareVmProviderRegistry providers, ExclusiveWork work) {
    this.store = store;
    this.providers = providers;
    this.work = work;
  }

  /** Does not hold up the other scheduled work while a hypervisor is slow. */
  @Scheduled(
      initialDelayString = "${muxon.marks.interval-ms:30000}",
      fixedDelayString = "${muxon.marks.interval-ms:30000}")
  public void start() {
    if (running.compareAndSet(false, true)) {
      executor.execute(
          () -> {
            try {
              run();
            } catch (RuntimeException e) {
              log.warn("VMs could not be marked on the hypervisor: {}", e.getMessage(), e);
            } finally {
              running.set(false);
            }
          });
    }
  }

  /** Marks the VMs that have no mark yet. */
  public void run() {
    work.runIfFree("vm-marks", this::markAll);
  }

  private void markAll() {
    Instant now = Instant.now();
    failed.values().removeIf(at -> at.isBefore(now.minus(RETRY)));
    // The VMs of a server that does not answer would all wait for it.
    Set<UUID> failing = new HashSet<>();
    for (VmToMark vm : store.vmsToMark(BATCH + failed.size())) {
      if (failed.containsKey(vm.id()) || (vm.nodeId() != null && failing.contains(vm.nodeId()))) {
        continue;
      }
      String error = mark(vm);
      if (error == null) {
        store.marked(vm.id());
      } else {
        log.warn("VM {} was not marked on the hypervisor: {}", vm.name(), error);
        failed.put(vm.id(), now);
        failing.add(vm.nodeId());
      }
    }
  }

  /** Returns what went wrong, or null. */
  private String mark(VmToMark vm) {
    try {
      VmProvider provider = providers.resolveProviderForTenantDatacenter(vm.grantId()).orElse(null);
      if (provider == null) {
        return "no provider available";
      }
      VmOperationResult result =
          provider.markVm(vm.id(), vm.externalId()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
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
