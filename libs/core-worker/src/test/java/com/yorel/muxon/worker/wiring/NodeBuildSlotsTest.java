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
package com.yorel.muxon.worker.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class NodeBuildSlotsTest {

  private final ExclusiveWork work = ExclusiveWork.withinProcess();
  private final NodeBuildSlots slots = new NodeBuildSlots(2, work);

  @Test
  void onlySoManyBuildsRunOnANodeAtOnce() throws Exception {
    assertEquals(2, mostAtOnce(slots, slots));
  }

  @Test
  void twoOrchestratorsShareTheSlotsOfANode() throws Exception {
    assertEquals(2, mostAtOnce(slots, new NodeBuildSlots(2, work)));
  }

  private static int mostAtOnce(NodeBuildSlots one, NodeBuildSlots other) throws Exception {
    AtomicInteger running = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();
    try (ExecutorService threads = Executors.newFixedThreadPool(6)) {
      for (int i = 0; i < 6; i++) {
        NodeBuildSlots slots = i % 2 == 0 ? one : other;
        threads.submit(
            () ->
                slots.build(
                    "pve1",
                    () -> {
                      most.accumulateAndGet(running.incrementAndGet(), Math::max);
                      sleep();
                      return running.decrementAndGet();
                    }));
      }
    }

    return most.get();
  }

  @Test
  void aBusyNodeDoesNotHoldUpAnother() throws Exception {
    NodeBuildSlots one = new NodeBuildSlots(1, work);
    CountDownLatch mayEnd = new CountDownLatch(1);
    try (ExecutorService threads = Executors.newSingleThreadExecutor()) {
      threads.submit(() -> one.build("pve1", () -> await(mayEnd)));

      assertEquals("built", one.build("pve2", () -> "built"));
      mayEnd.countDown();
    }
  }

  @Test
  void aFailedBuildFreesItsSlot() {
    NodeBuildSlots one = new NodeBuildSlots(1, work);
    assertThrows(
        IllegalStateException.class,
        () ->
            one.build(
                "pve1",
                () -> {
                  throw new IllegalStateException("boom");
                }));

    assertEquals("built", one.build("pve1", () -> "built"));
  }

  private static boolean await(CountDownLatch latch) {
    try {
      return latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void sleep() {
    try {
      Thread.sleep(100);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }
}
