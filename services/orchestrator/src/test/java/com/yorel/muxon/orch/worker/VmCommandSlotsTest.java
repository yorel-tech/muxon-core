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
package com.yorel.muxon.orch.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class VmCommandSlotsTest {

  private final VmCommandSlots slots = new VmCommandSlots(4);
  private final List<String> events = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    slots.stop();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aDeleteWaitsForTheCreateOfTheSameVm() {
    UUID vm = UUID.randomUUID();
    CountDownLatch createMayEnd = new CountDownLatch(1);
    CountDownLatch deleted = new CountDownLatch(1);

    slots.run(
        vm,
        () -> {
          await(createMayEnd);
          events.add("created");
        },
        () -> {});
    slots.run(vm, () -> events.add("deleted"), deleted::countDown);
    assertFalse(events.contains("deleted"));
    createMayEnd.countDown();
    await(deleted);

    assertEquals(List.of("created", "deleted"), events);
  }

  @Test
  void aFailedCommandFreesItsSlotAndDoesNotBlockTheNextOne() {
    UUID vm = UUID.randomUUID();
    CountDownLatch done = new CountDownLatch(2);

    slots.run(
        vm,
        () -> {
          throw new IllegalStateException("boom");
        },
        done::countDown);
    slots.run(vm, () -> events.add("next"), done::countDown);
    await(done);

    assertEquals(List.of("next"), events);
    assertEquals(4, slots.free());
  }

  @Test
  void longTransfersTakeNoSlotButKeepTheOrderOfTheirVm() {
    UUID restored = UUID.randomUUID();
    CountDownLatch transfersMayEnd = new CountDownLatch(1);
    for (int i = 0; i < 10; i++) {
      slots.runApart(i == 0 ? restored : UUID.randomUUID(), () -> await(transfersMayEnd));
    }
    CountDownLatch other = new CountDownLatch(1);
    CountDownLatch same = new CountDownLatch(1);

    slots.run(restored, () -> events.add("same"), same::countDown);
    slots.run(UUID.randomUUID(), () -> events.add("other"), other::countDown);
    await(other);
    assertEquals(List.of("other"), events);
    transfersMayEnd.countDown();
    await(same);

    assertEquals(List.of("other", "same"), events);
  }

  @Test
  void lessThanOneSlotIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> new VmCommandSlots(0));
    assertTrue(slots.free() > 0);
  }
}
