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

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Limits how many VMs are built on one node at the same time, so that copying disks does not swamp
 * its storage, whatever number of orchestrators there is. A build past the limit waits for one to
 * finish.
 */
@Component
public class NodeBuildSlots {

  private static final long RETRY_MILLIS = 500;

  private final int perNode;
  private final ExclusiveWork work;
  private final Map<String, Semaphore> nodes = new ConcurrentHashMap<>();

  public NodeBuildSlots(
      @Value("${muxon.worker.creates-per-node:4}") int perNode, ExclusiveWork work) {
    if (perNode < 1) {
      throw new IllegalArgumentException("muxon.worker.creates-per-node must be at least 1");
    }
    this.perNode = perNode;
    this.work = work;
  }

  public <T> T build(String node, Supplier<T> build) {
    Semaphore slots = nodes.computeIfAbsent(node, key -> new Semaphore(perNode, true));
    slots.acquireUninterruptibly();
    try (ExclusiveWork.Claim claim = claimSlot(node)) {
      return build.get();
    } finally {
      slots.release();
    }
  }

  /** Other orchestrators may use slots of the node too. */
  private ExclusiveWork.Claim claimSlot(String node) {
    while (true) {
      for (int slot = 1; slot <= perNode; slot++) {
        Optional<ExclusiveWork.Claim> claim = work.tryClaim("build:" + node + ":" + slot);
        if (claim.isPresent()) {
          return claim.get();
        }
      }
      try {
        Thread.sleep(RETRY_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while waiting to build on " + node, e);
      }
    }
  }
}
