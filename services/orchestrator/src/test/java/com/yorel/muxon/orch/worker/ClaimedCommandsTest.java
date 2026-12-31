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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.ClaimLostException;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class ClaimedCommandsTest {

  private final CommandQueue queue = mock(CommandQueue.class);
  private final ClaimedCommands claimed = new ClaimedCommands(queue, 120);
  private final CommandMessage command =
      CommandMessage.builder()
          .id(UUID.randomUUID())
          .claimId(UUID.randomUUID())
          .queueType("VM_CREATE_COMMAND")
          .entityType(EntityType.VM)
          .entityId(UUID.randomUUID())
          .checkpoint(Map.of("task", "UPID:1"))
          .build();

  @AfterEach
  void stop() {
    claimed.stop();
  }

  @Test
  void aCommandThatNobodyEndedFails() {
    run(
        () -> {
          throw new IllegalStateException("boom");
        });

    verify(queue).markFailed(command, "boom");
  }

  @Test
  void aCommandWhoseClaimWasLostIsLeftToTheOtherWorker() {
    run(
        () -> {
          throw new IllegalStateException(new ClaimLostException(command.id()));
        });

    verifyLeftAlone();
  }

  @Test
  void aCommandIsNotFailedBecauseTheDatabaseWasAway() {
    run(
        () -> {
          throw new DataAccessResourceFailureException("connection refused");
        });

    verifyLeftAlone();
  }

  @Test
  void theCommandSeesAndExtendsWhatEarlierAttemptsSaved() {
    run(
        () -> {
          CommandCheckpoint checkpoint = CommandCheckpoint.current();
          Map<String, Object> state = new HashMap<>(checkpoint.state());
          state.put("step", "start");
          checkpoint.save(state);
          assertEquals(state, CommandCheckpoint.current().state());
        });

    verify(queue).saveCheckpoint(command, Map.of("task", "UPID:1", "step", "start"));
    verify(queue, never()).markFailed(any(CommandMessage.class), any());
    assertEquals(Map.of(), CommandCheckpoint.current().state());
  }

  @Test
  void progressThatCannotBeStoredStopsTheAttempt() {
    doThrow(new IllegalStateException("no connection")).when(queue).saveCheckpoint(any(), any());

    run(() -> CommandCheckpoint.current().save(Map.of("step", "start")));

    verifyLeftAlone();
  }

  private void run(Runnable work) {
    claimed.add(command);
    claimed.run(command, work);
  }

  private void verifyLeftAlone() {
    verify(queue, never()).markFailed(any(CommandMessage.class), any());
    claimed.renew();
    verify(queue, never()).renewClaim(any());
  }
}
