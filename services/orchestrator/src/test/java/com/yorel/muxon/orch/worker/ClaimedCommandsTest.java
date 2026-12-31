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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class ClaimedCommandsTest {

  private final CommandQueue queue = mock(CommandQueue.class);
  private final ClaimedCommands claimed = new ClaimedCommands(queue, 120, 5);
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
    claimed.close();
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

  @Test
  void whatHasNotStartedIsGivenBackWhenTheProcessStops() {
    AtomicBoolean ran = new AtomicBoolean();
    claimed.start();
    claimed.add(command);

    claimed.stop();
    claimed.run(command, () -> ran.set(true));

    verify(queue).releaseClaim(command);
    assertFalse(ran.get());
    assertFalse(claimed.accepting());
  }

  @Test
  void aCommandThatIsClaimedWhileTheProcessStopsIsGivenBack() {
    claimed.stop();

    claimed.add(command);

    verify(queue).releaseClaim(command);
  }

  @Test
  void theProcessWaitsForWhatIsRunning() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    AtomicBoolean ended = new AtomicBoolean();
    claimed.add(command);
    Thread worker =
        Thread.ofPlatform()
            .start(
                () ->
                    claimed.run(
                        command,
                        () -> {
                          started.countDown();
                          sleep(500);
                          ended.set(true);
                        }));
    started.await();

    claimed.stop();

    assertTrue(ended.get());
    verify(queue, never()).releaseClaim(any());
    worker.join();
  }

  @Test
  void theProcessDoesNotWaitForEver() throws Exception {
    ClaimedCommands impatient = new ClaimedCommands(queue, 120, 0);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch end = new CountDownLatch(1);
    impatient.add(command);
    Thread worker =
        Thread.ofPlatform()
            .start(
                () ->
                    impatient.run(
                        command,
                        () -> {
                          started.countDown();
                          try {
                            end.await();
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                        }));
    started.await();

    impatient.stop();

    verify(queue, never()).releaseClaim(any());
    end.countDown();
    worker.join();
    impatient.close();
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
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
