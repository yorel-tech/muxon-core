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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class NodeMoveSlotsTest {

  private final ExclusiveWork work = ExclusiveWork.withinProcess();
  private final NodeMoveSlots slots = new NodeMoveSlots(1, work);

  @Test
  void aMoveHoldsASlotOnBothNodes() {
    Optional<String> done =
        slots.move(
            List.of("b", "a"),
            () -> false,
            () -> {
              assertTrue(work.tryClaim("move:a:1").isEmpty());
              assertTrue(work.tryClaim("move:b:1").isEmpty());
              return "done";
            });

    assertEquals(Optional.of("done"), done);
    assertTrue(work.tryClaim("move:a:1").isPresent());
    assertTrue(work.tryClaim("move:b:1").isPresent());
  }

  @Test
  void movesInOppositeDirectionsRunOneAfterTheOther() throws Exception {
    CountDownLatch firstRuns = new CountDownLatch(1);
    CountDownLatch goOn = new CountDownLatch(1);
    AtomicBoolean firstDone = new AtomicBoolean();
    CompletableFuture<Void> first =
        CompletableFuture.runAsync(
            () ->
                slots.move(
                    List.of("a", "b"),
                    () -> false,
                    () -> {
                      firstRuns.countDown();
                      await(goOn);
                      firstDone.set(true);
                      return "first";
                    }));
    assertTrue(firstRuns.await(5, TimeUnit.SECONDS));
    CompletableFuture<Boolean> second =
        CompletableFuture.supplyAsync(
            () -> slots.move(List.of("b", "a"), () -> false, firstDone::get).orElseThrow());
    goOn.countDown();

    first.get(5, TimeUnit.SECONDS);
    assertTrue(second.get(5, TimeUnit.SECONDS));
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aCancelledMoveDoesNotWaitAndKeepsNoSlot() {
    try (ExclusiveWork.Claim taken = work.tryClaim("move:b:1").orElseThrow()) {
      AtomicBoolean asked = new AtomicBoolean();
      assertEquals(
          Optional.empty(),
          slots.move(List.of("a", "b"), () -> asked.getAndSet(true), () -> "done"));
      assertTrue(work.tryClaim("move:a:1").isPresent());
      assertTrue(taken.held());
    }
    assertFalse(work.tryClaim("move:b:1").isEmpty());
  }

  @Test
  void zeroSlotsAreRefused() {
    assertThrows(IllegalArgumentException.class, () -> new NodeMoveSlots(0, work));
  }
}
