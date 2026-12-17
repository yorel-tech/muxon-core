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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** In-memory reservation: adoption, exclusions, and a parallel unique-tag race. */
class VlanReservationServiceTest {

  private final MemoryStore store = new MemoryStore();
  private final VlanReservationService service = new VlanReservationService(store);
  private final UUID fabric = UUID.randomUUID();

  @Test
  void retryAdoptsTheExistingTag() {
    UUID owner = UUID.randomUUID();
    int first = service.reserveOrAdopt(fabric, owner, 100, 110, List.of());
    int second = service.reserveOrAdopt(fabric, owner, 100, 110, List.of());
    assertEquals(first, second);
    assertEquals(1, store.rows.size());
  }

  @Test
  void skipsExcludedAndAlreadyReservedTags() {
    store.insertReserved(fabric, UUID.randomUUID(), 100);
    store.insertReserved(fabric, UUID.randomUUID(), 101);
    int tag = service.reserveOrAdopt(fabric, UUID.randomUUID(), 100, 110, List.of(102));
    assertEquals(103, tag);
  }

  @Test
  void parallelReservationsNeverShareATag() throws Exception {
    int width = 10;
    ExecutorService pool = Executors.newFixedThreadPool(width);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> tasks = new ArrayList<>();
    try {
      for (int i = 0; i < width; i++) {
        tasks.add(
            pool.submit(
                () -> {
                  start.await();
                  return service.reserveOrAdopt(fabric, UUID.randomUUID(), 200, 209, List.of());
                }));
      }
      start.countDown();
      Set<Integer> tags = new HashSet<>();
      for (Future<Integer> task : tasks) {
        tags.add(task.get());
      }
      assertEquals(width, tags.size());
      assertEquals(200, tags.stream().mapToInt(Integer::intValue).min().orElseThrow());
      assertEquals(209, tags.stream().mapToInt(Integer::intValue).max().orElseThrow());
    } finally {
      pool.shutdownNow();
    }
    IllegalStateException exhausted =
        assertThrows(
            IllegalStateException.class,
            () -> service.reserveOrAdopt(fabric, UUID.randomUUID(), 200, 209, List.of()));
    assertTrue(exhausted.getMessage().contains("exhausted"));
  }

  private static final class MemoryStore implements VlanAllocationStore {
    private final Map<UUID, Integer> rows = new HashMap<>();

    @Override
    public synchronized Optional<Integer> findOwnerVlan(UUID fabricNetworkId, UUID ownerId) {
      return Optional.ofNullable(rows.get(ownerId));
    }

    @Override
    public synchronized Set<Integer> usedVlans(UUID fabricNetworkId) {
      return Set.copyOf(rows.values());
    }

    @Override
    public synchronized boolean insertReserved(UUID fabricNetworkId, UUID ownerId, int vlan) {
      if (rows.containsKey(ownerId) || rows.containsValue(vlan)) {
        return false;
      }
      rows.put(ownerId, vlan);
      return true;
    }

    @Override
    public synchronized void updateStatus(UUID fabricNetworkId, UUID ownerId, String status) {}

    @Override
    public synchronized void delete(UUID fabricNetworkId, UUID ownerId) {
      rows.remove(ownerId);
    }
  }
}
