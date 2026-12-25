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

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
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
            answers(100, 101),
            vmid -> {
              if (vmid == 100) {
                throw new IllegalStateException("VM 100 already exists");
              }
              return "task";
            });

    assertEquals(101, claimed.vmid());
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
                answers(100, 100),
                vmid -> {
                  requests.incrementAndGet();
                  throw new IllegalStateException("no permission");
                }));
    assertEquals(1, requests.get());
  }

  @Test
  void itGivesUpAfterFiveNumbers() {
    AtomicInteger requests = new AtomicInteger();

    assertThrows(
        IllegalStateException.class,
        () ->
            ProxmoxVmidClaim.claim(
                "c",
                answers(100, 101, 102, 103, 104, 105),
                vmid -> {
                  requests.incrementAndGet();
                  throw new IllegalStateException("taken");
                }));
    assertEquals(5, requests.get());
  }
}
