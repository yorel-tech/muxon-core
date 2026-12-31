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

import com.yorel.muxon.api.model.EntityType;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Transport-agnostic port for sending and consuming commands. Implementations may use a database
 * table (OSS) or a message bus provided by enterprise extensions.
 */
public interface CommandQueue {

  /**
   * Enqueue a command for async processing.
   *
   * @param command the command message (id may be null; implementation may assign one)
   * @return the id assigned to the command (for DB this is the persisted entity id)
   */
  UUID sendCommand(CommandMessage command);

  /**
   * Whether a command sent in a transaction is stored with it, or not at all when it is rolled
   * back.
   */
  default boolean joinsTransactions() {
    return false;
  }

  /**
   * Claims pending commands of the given entity type. Commands that depend on each other, such as
   * two for one VM, are only handed out one after the other. The caller must end each one with
   * {@link #markCompleted}, {@link #completeWithPayload} or {@link #markFailed}, and call {@link
   * #renewClaim} until then.
   *
   * @param entityType filter by entity type (e.g. VM)
   * @param limit maximum number of commands to return
   * @return list of commands to process (may be empty)
   */
  List<CommandMessage> pollCommands(EntityType entityType, int limit);

  /**
   * Marks a command as completed. Joins the caller's transaction, so what the caller reports about
   * the command is stored together with its end, or not at all.
   *
   * @param command a command returned by pollCommands
   * @throws ClaimLostException when the worker no longer holds the command
   */
  default void markCompleted(CommandMessage command) {
    markCompleted(command.id());
  }

  /**
   * Completes a command and replaces its payload in one step. Use this when the API waits for
   * {@code COMPLETED} and then reads the payload (e.g. console resolve).
   *
   * @throws ClaimLostException when the worker no longer holds the command
   */
  default void completeWithPayload(CommandMessage command, Map<String, Object> payload) {
    completeWithPayload(command.id(), payload);
  }

  /**
   * Marks a command as failed. Joins the caller's transaction like {@link
   * #markCompleted(CommandMessage)}.
   *
   * @throws ClaimLostException when the worker no longer holds the command
   */
  default void markFailed(CommandMessage command, String errorMessage) {
    markFailed(command.id(), errorMessage);
  }

  /** For queues whose claims do not expire. */
  default void markCompleted(UUID commandId) {
    throw new UnsupportedOperationException("This queue needs the claimed command");
  }

  /** For queues whose claims do not expire. */
  default void completeWithPayload(UUID commandId, Map<String, Object> payload) {
    throw new UnsupportedOperationException("This queue needs the claimed command");
  }

  /** For queues whose claims do not expire. */
  default void markFailed(UUID commandId, String errorMessage) {
    throw new UnsupportedOperationException("This queue needs the claimed command");
  }

  /**
   * Extends the claim on a command that is waiting or running.
   *
   * @return false when the worker no longer holds the command
   */
  default boolean renewClaim(CommandMessage command) {
    return true;
  }

  /**
   * Makes sure that the worker still holds the command, until the caller's transaction ends.
   *
   * @throws ClaimLostException when it does not
   */
  default void requireClaim(CommandMessage command) {}

  /**
   * Stores what the command has set in motion. A later attempt finds it in {@link
   * CommandMessage#checkpoint()}.
   *
   * @throws ClaimLostException when the worker no longer holds the command
   */
  default void saveCheckpoint(CommandMessage command, Map<String, Object> state) {}

  /** Gives back a command that was claimed and not started, so that another worker can take it. */
  default void releaseClaim(CommandMessage command) {}

  /** Number of queue entries, events included, whose claim ended without a result. */
  default int countExpiredClaims() {
    return 0;
  }

  /**
   * Makes entries whose claim ended available again.
   *
   * @return number of entries released
   */
  default int releaseExpiredClaims() {
    return 0;
  }
}
