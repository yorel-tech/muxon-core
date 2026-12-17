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
package com.yorel.muxon.edge;

import com.yorel.muxon.providers.network.EdgeDesiredState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Per-VPC generation memory. The active generation is monotonic; the previous one is retained so
 * rollback can restore it. Callers commit only after the dataplane apply succeeds.
 */
public final class GenerationStore {

  private record Slot(EdgeDesiredState current, EdgeDesiredState previous) {}

  private final Map<UUID, Slot> slots = new LinkedHashMap<>();

  public synchronized long generation(UUID vpcId) {
    Slot slot = slots.get(vpcId);
    return slot == null ? 0L : slot.current().generation();
  }

  public synchronized EdgeDesiredState current(UUID vpcId) {
    Slot slot = slots.get(vpcId);
    return slot == null ? null : slot.current();
  }

  public synchronized EdgeDesiredState previous(UUID vpcId) {
    Slot slot = slots.get(vpcId);
    return slot == null ? null : slot.previous();
  }

  public synchronized List<EdgeDesiredState> active() {
    List<EdgeDesiredState> states = new ArrayList<>();
    for (Slot slot : slots.values()) {
      states.add(slot.current());
    }
    return states;
  }

  /** Active states with one VPC replaced or inserted. Does not mutate the store. */
  public synchronized List<EdgeDesiredState> preview(EdgeDesiredState replacement) {
    List<EdgeDesiredState> states = new ArrayList<>();
    boolean replaced = false;
    for (Slot slot : slots.values()) {
      if (slot.current().vpcId().equals(replacement.vpcId())) {
        states.add(replacement);
        replaced = true;
      } else {
        states.add(slot.current());
      }
    }
    if (!replaced) {
      states.add(replacement);
    }
    return states;
  }

  public synchronized void commit(EdgeDesiredState next) {
    Slot existing = slots.get(next.vpcId());
    EdgeDesiredState previous = existing == null ? null : existing.current();
    slots.put(next.vpcId(), new Slot(next, previous));
  }

  /** Swaps current and previous. Caller has already re-applied {@code previous}. */
  public synchronized void commitRollback(UUID vpcId) {
    Slot slot = slots.get(vpcId);
    if (slot == null || slot.previous() == null) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "no previous generation for " + vpcId);
    }
    slots.put(vpcId, new Slot(slot.previous(), slot.current()));
  }
}
