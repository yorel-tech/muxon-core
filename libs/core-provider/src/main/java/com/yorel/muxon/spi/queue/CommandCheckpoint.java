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
package com.yorel.muxon.spi.queue;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What a command has already set in motion on the hypervisor. It is stored with the command, so
 * that a retry after a worker died can follow the earlier attempt instead of repeating it.
 */
public interface CommandCheckpoint {

  /** For work that no queued command stands behind. Forgets what is saved. */
  CommandCheckpoint NONE =
      new CommandCheckpoint() {
        @Override
        public Map<String, Object> state() {
          return Map.of();
        }

        @Override
        public void save(Map<String, Object> state) {}
      };

  /** What was saved last, by this attempt or an earlier one. Empty when nothing was. */
  Map<String, Object> state();

  /**
   * Replaces the state. It is stored when this returns.
   *
   * @throws CommandInterruptedException when it cannot be stored. The caller must then not take the
   *     step that it wanted to record.
   */
  void save(Map<String, Object> state);

  /** Adds entries to the state, or replaces them, and leaves the others as they are. */
  default void put(Map<String, Object> entries) {
    Map<String, Object> state = new HashMap<>(state());
    state.putAll(entries);
    save(state);
  }

  /** The checkpoint of the command that the current thread carries out, or {@link #NONE}. */
  static CommandCheckpoint current() {
    CommandCheckpoint checkpoint = CurrentCheckpoint.VALUE.get();
    return checkpoint == null ? NONE : checkpoint;
  }

  /** Runs the work with this checkpoint as the {@link #current()} one. */
  default <T> T during(Supplier<T> work) {
    CommandCheckpoint before = CurrentCheckpoint.VALUE.get();
    CurrentCheckpoint.VALUE.set(this);
    try {
      return work.get();
    } finally {
      if (before == null) {
        CurrentCheckpoint.VALUE.remove();
      } else {
        CurrentCheckpoint.VALUE.set(before);
      }
    }
  }
}
