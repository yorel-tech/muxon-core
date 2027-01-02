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
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Limits how many moves a node takes part in at the same time, whatever number of orchestrators
 * there is. A move counts on both its nodes.
 */
@Component
public class NodeMoveSlots {

  private static final long RETRY_MILLIS = 1000;

  private final int perNode;
  private final ExclusiveWork work;

  public NodeMoveSlots(@Value("${muxon.worker.moves-per-node:1}") int perNode, ExclusiveWork work) {
    if (perNode < 1) {
      throw new IllegalArgumentException("muxon.worker.moves-per-node must be at least 1");
    }
    this.perNode = perNode;
    this.work = work;
  }

  /**
   * Runs a move when all its nodes have a free slot.
   *
   * @param isCancelled asked while it waits
   * @return nothing when it was cancelled before its turn
   */
  public <T> Optional<T> move(
      Collection<String> nodes, BooleanSupplier isCancelled, Supplier<T> move) {
    // In one order, so that two moves between the same nodes never hold one slot each for long.
    List<String> ordered = nodes.stream().distinct().sorted().toList();
    while (true) {
      if (isCancelled.getAsBoolean()) {
        return Optional.empty();
      }
      Deque<ExclusiveWork.Claim> claims = new ArrayDeque<>();
      try {
        for (String node : ordered) {
          claimSlot(node).ifPresent(claims::push);
          if (claims.size() <= ordered.indexOf(node)) {
            break;
          }
        }
        if (claims.size() == ordered.size()) {
          return Optional.of(move.get());
        }
      } finally {
        claims.forEach(ExclusiveWork.Claim::close);
      }
      try {
        Thread.sleep(RETRY_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while a move waited for its turn", e);
      }
    }
  }

  private Optional<ExclusiveWork.Claim> claimSlot(String node) {
    for (int slot = 1; slot <= perNode; slot++) {
      Optional<ExclusiveWork.Claim> claim = work.tryClaim("move:" + node + ":" + slot);
      if (claim.isPresent()) {
        return claim;
      }
    }
    return Optional.empty();
  }
}
