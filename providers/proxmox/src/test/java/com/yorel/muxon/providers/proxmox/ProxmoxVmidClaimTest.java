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

import com.yorel.muxon.spi.queue.CommandInterruptedException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ProxmoxVmidClaimTest {

  private static ProxmoxVmidClaim.NextId answers(Integer... ids) {
    Queue<Integer> queue = new ArrayDeque<>(List.of(ids));
    return queue::remove;
  }

  @Test
  void aNumberTakenByAnotherClientIsGivenUpForTheNext() throws Exception {
    var claimed =
        ProxmoxVmidClaim.claim(
            "a",
            Set.of(),
            answers(100, 101),
            vmid -> {
              if (vmid == 100) {
                throw new IllegalStateException("VM 100 already exists");
              }
              return "task";
            });

    assertTrue(claimed.vmid() > 101 && claimed.vmid() <= 150, "" + claimed.vmid());
    assertEquals("task", claimed.result());
  }

  @Test
  void anotherFailureIsNotRetried() {
    AtomicInteger requests = new AtomicInteger();

    assertThrows(
        IllegalStateException.class,
        () ->
            ProxmoxVmidClaim.claim(
                "b",
                Set.of(),
                answers(100, 100),
                vmid -> {
                  requests.incrementAndGet();
                  throw new IllegalStateException("no permission");
                }));
    assertEquals(1, requests.get());
  }

  @Test
  void aVmWhoseTaskCouldNotBeStoredIsNotCreatedTwice() {
    AtomicInteger requests = new AtomicInteger();

    assertThrows(
        CommandInterruptedException.class,
        () ->
            ProxmoxVmidClaim.claim(
                "e",
                Set.of(),
                answers(100, 101, 102),
                vmid -> {
                  if (requests.incrementAndGet() == 1) {
                    throw new CommandInterruptedException(
                        "The progress could not be stored", new IllegalStateException());
                  }
                  return "task";
                }));
    assertEquals(1, requests.get());
  }

  @Test
  void itGivesUpAfterTenNumbers() {
    AtomicInteger requests = new AtomicInteger();

    assertThrows(
        IllegalStateException.class,
        () ->
            ProxmoxVmidClaim.claim(
                "c",
                Set.of(),
                answers(100, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110),
                vmid -> {
                  requests.incrementAndGet();
                  throw new IllegalStateException("taken");
                }));
    assertEquals(10, requests.get());
  }

  @Test
  void aNumberWithBackupsOfAnEarlierVmIsNotUsed() throws Exception {
    var claimed = ProxmoxVmidClaim.claim("d", Set.of(105, 106), answers(105), vmid -> "task");

    assertEquals(107, claimed.vmid());
  }

  /** Each key has a lock of its own, as each process has. */
  @Test
  void threeOrchestratorsThatBuildAtFullSpeedAllGetNumbers() throws Exception {
    Set<Integer> taken = ConcurrentHashMap.newKeySet();
    ProxmoxVmidClaim.NextId nextId =
        () -> {
          int id = 100;
          while (taken.contains(id)) {
            id++;
          }
          Thread.sleep(0, 200_000);
          return id;
        };
    ProxmoxVmidClaim.Create<String> create =
        vmid -> {
          Thread.sleep(0, 200_000);
          if (!taken.add(vmid)) {
            throw new IllegalStateException("VM " + vmid + " already exists");
          }
          return "task";
        };
    List<Callable<Void>> orchestrators =
        Stream.of("one", "two", "three")
            .<Callable<Void>>map(
                process ->
                    () -> {
                      for (int i = 0; i < 300; i++) {
                        ProxmoxVmidClaim.claim(process, Set.of(), nextId, create);
                      }
                      return null;
                    })
            .toList();

    try (var threads = Executors.newFixedThreadPool(3)) {
      for (var done : threads.invokeAll(orchestrators)) {
        done.get();
      }
    }

    assertEquals(900, taken.size());
  }
}
