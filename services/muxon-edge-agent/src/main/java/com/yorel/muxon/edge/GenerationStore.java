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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/**
 * Per-VPC generation memory. The active generation is monotonic; the previous one is retained so
 * rollback can restore it. Callers commit only after the dataplane apply succeeds.
 *
 * <p>With a file, every commit is written to disk so a restarted agent can reinstall its state.
 */
public final class GenerationStore {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final FileAttribute<Set<PosixFilePermission>> OWNER_ONLY =
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

  /** {@code table} never changes while the VPC is known to this agent. */
  public record Slot(EdgeDesiredState current, EdgeDesiredState previous, int table) {}

  private record Contents(List<Slot> slots) {}

  private final Map<UUID, Slot> slots = new LinkedHashMap<>();
  private final Path file;

  public GenerationStore() {
    this(null);
  }

  public GenerationStore(Path file) {
    this.file = file;
    if (file != null && Files.exists(file)) {
      try {
        for (Slot slot : MAPPER.readValue(Files.readString(file), Contents.class).slots()) {
          slots.put(slot.current().vpcId(), slot);
        }
      } catch (IOException | RuntimeException e) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "unable to read edge state " + file);
      }
    }
  }

  /** The VPC's routing table: the one it already has, or a free one derived from its id. */
  public synchronized int table(UUID vpcId) {
    Slot slot = slots.get(vpcId);
    if (slot != null) {
      return slot.table();
    }
    Set<Integer> taken = new HashSet<>();
    for (Slot other : slots.values()) {
      taken.add(other.table());
    }
    int table = EdgeNames.tableId(vpcId);
    while (taken.contains(table)) {
      table++;
    }
    return table;
  }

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
    put(new Slot(next, previous, table(next.vpcId())));
  }

  /** Swaps current and previous. Caller has already re-applied {@code previous}. */
  public synchronized void commitRollback(UUID vpcId) {
    Slot slot = slots.get(vpcId);
    if (slot == null || slot.previous() == null) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "no previous generation for " + vpcId);
    }
    put(new Slot(slot.previous(), slot.current(), slot.table()));
  }

  private void put(Slot slot) {
    Map<UUID, Slot> updated = new LinkedHashMap<>(slots);
    updated.put(slot.current().vpcId(), slot);
    if (file != null) {
      try {
        Path staged = file.resolveSibling(file.getFileName() + ".new");
        // For the owner only, because the state holds the pre-shared keys of VPN tunnels.
        Files.deleteIfExists(staged);
        Files.createFile(staged, OWNER_ONLY);
        Files.writeString(
            staged, MAPPER.writeValueAsString(new Contents(List.copyOf(updated.values()))));
        Files.move(
            staged, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException e) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.APPLY_FAILED, "unable to save edge state: " + e.getMessage());
      }
    }
    slots.put(slot.current().vpcId(), slot);
  }
}
