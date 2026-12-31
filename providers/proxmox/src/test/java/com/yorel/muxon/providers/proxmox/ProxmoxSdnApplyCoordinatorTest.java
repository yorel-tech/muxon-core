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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** Serialized, coalesced SDN applies: one apply covers every mutation that precedes it. */
class ProxmoxSdnApplyCoordinatorTest {

  private static final Supplier<ExclusiveWork.Claim> APPLIES =
      () -> ExclusiveWork.withinProcess().tryClaim("sdn").orElseThrow();

  @Test
  void singleCallerAppliesOnce() throws Exception {
    ProxmoxSdnApplyCoordinator coordinator = new ProxmoxSdnApplyCoordinator(APPLIES);
    AtomicInteger applies = new AtomicInteger();

    long gen = coordinator.nextGeneration();
    coordinator.awaitApplied(
        gen,
        () -> {
          applies.incrementAndGet();
          return null;
        });

    assertEquals(1, applies.get());
  }

  @Test
  void alreadyAppliedGenerationSkipsWork() throws Exception {
    ProxmoxSdnApplyCoordinator coordinator = new ProxmoxSdnApplyCoordinator(APPLIES);
    AtomicInteger applies = new AtomicInteger();

    long first = coordinator.nextGeneration();
    coordinator.awaitApplied(
        first,
        () -> {
          applies.incrementAndGet();
          return null;
        });
    coordinator.awaitApplied(
        first,
        () -> {
          applies.incrementAndGet();
          return null;
        });

    assertEquals(1, applies.get());
  }

  @Test
  void concurrentCallersCoalesceIntoOneApply() throws Exception {
    ProxmoxSdnApplyCoordinator coordinator = new ProxmoxSdnApplyCoordinator(APPLIES);
    AtomicInteger applies = new AtomicInteger();
    CountDownLatch applyStarted = new CountDownLatch(1);
    CountDownLatch releaseApply = new CountDownLatch(1);

    // Both threads claim and "mutate" before either may apply.
    long genA = coordinator.nextGeneration();
    long genB = coordinator.nextGeneration();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> first =
          pool.submit(
              () -> {
                coordinator.awaitApplied(
                    genA,
                    () -> {
                      applies.incrementAndGet();
                      applyStarted.countDown();
                      assertTrue(releaseApply.await(10, TimeUnit.SECONDS));
                      return null;
                    });
                return null;
              });
      assertTrue(applyStarted.await(10, TimeUnit.SECONDS));
      Future<?> second =
          pool.submit(
              () -> {
                coordinator.awaitApplied(
                    genB,
                    () -> {
                      applies.incrementAndGet();
                      return null;
                    });
                return null;
              });
      releaseApply.countDown();
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, applies.get());
  }

  @Test
  void laterMutationTriggersANewApply() throws Exception {
    ProxmoxSdnApplyCoordinator coordinator = new ProxmoxSdnApplyCoordinator(APPLIES);
    AtomicInteger applies = new AtomicInteger();

    long first = coordinator.nextGeneration();
    coordinator.awaitApplied(
        first,
        () -> {
          applies.incrementAndGet();
          return null;
        });
    long second = coordinator.nextGeneration();
    coordinator.awaitApplied(
        second,
        () -> {
          applies.incrementAndGet();
          return null;
        });

    assertEquals(2, applies.get());
  }

  @Test
  void failedApplyFailsWaitersAndAllowsRetry() throws Exception {
    ProxmoxSdnApplyCoordinator coordinator = new ProxmoxSdnApplyCoordinator(APPLIES);
    AtomicInteger applies = new AtomicInteger();

    long gen = coordinator.nextGeneration();
    RuntimeException boom = new RuntimeException("apply exploded");
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                coordinator.awaitApplied(
                    gen,
                    () -> {
                      applies.incrementAndGet();
                      throw boom;
                    }));
    assertEquals("apply exploded", failure.getMessage());
    coordinator.awaitApplied(
        gen,
        () -> {
          applies.incrementAndGet();
          return null;
        });
    assertEquals(2, applies.get());
  }

  @Test
  void nodeFromUpidExtractsNode() {
    assertEquals("pve1", ProxmoxSdnApplyCoordinator.nodeFromUpid("UPID:pve1:0001:2:sdn:root@pam:"));
    assertThrows(ProxmoxApiException.class, () -> ProxmoxSdnApplyCoordinator.nodeFromUpid("bogus"));
    assertThrows(ProxmoxApiException.class, () -> ProxmoxSdnApplyCoordinator.nodeFromUpid(null));
  }

  @Test
  void twoCopiesOfMuxonNeverApplyAtTheSameTime() throws Exception {
    ExclusiveWork work = ExclusiveWork.withinProcess();
    AtomicInteger running = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();
    try (var threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      java.util.concurrent.Callable<Void> copy =
          () -> {
            var coordinator =
                new ProxmoxSdnApplyCoordinator(
                    () -> work.claim("sdn:pve", java.time.Duration.ofSeconds(10)));
            coordinator.awaitApplied(
                coordinator.nextGeneration(),
                () -> {
                  most.accumulateAndGet(running.incrementAndGet(), Math::max);
                  Thread.sleep(200);
                  running.decrementAndGet();
                  return null;
                });
            return null;
          };
      for (var result : threads.invokeAll(java.util.List.of(copy, copy))) {
        result.get();
      }
    }

    assertEquals(1, most.get());
  }
}
