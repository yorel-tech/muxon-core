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
package com.yorel.muxon.worker;

import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.PayloadKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Reports what a worker is doing on a job, and ends the command behind it. Workers never write job
 * rows: the orchestrator applies these events.
 *
 * <p>Except for {@link #completed}, each event commits on its own, so it is visible while the
 * caller's transaction is still open and survives if that transaction rolls back.
 *
 * <p>Every method throws {@link com.yorel.muxon.spi.queue.ClaimLostException} when the worker no
 * longer holds the command, and then reports nothing.
 */
@Component
public class JobEventPublisher {

  /** Must stay well below {@code muxon.tasks.stale-threshold}, after which a job is failed. */
  static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(60);

  private static final Logger log = LoggerFactory.getLogger(JobEventPublisher.class);

  @Autowired private CommandQueue commandQueue;
  @Autowired private TaskEventQueue taskEventQueue;
  @Autowired private TransactionOperations transactions;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void started(CommandMessage command, UUID jobId, String currentStep) {
    commandQueue.requireClaim(command);
    publish(command, jobId, TaskEventTypes.STARTED, Map.of(PayloadKeys.CURRENT_STEP, currentStep));
  }

  /** Names the step the job is on. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void step(CommandMessage command, UUID jobId, String currentStep) {
    commandQueue.requireClaim(command);
    publish(
        command, jobId, TaskEventTypes.HEARTBEAT, Map.of(PayloadKeys.CURRENT_STEP, currentStep));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void progress(CommandMessage command, UUID jobId, int percentage) {
    commandQueue.requireClaim(command);
    publish(
        command,
        jobId,
        TaskEventTypes.HEARTBEAT,
        Map.of(PayloadKeys.PROGRESS_PERCENTAGE, percentage));
  }

  /**
   * Completes the command and its job. Joins the caller's transaction, so both are only reported
   * complete if the results are saved.
   *
   * @param resultJson the job result as a JSON object
   */
  @Transactional
  public void completed(CommandMessage command, UUID jobId, String resultJson) {
    commandQueue.markCompleted(command);
    publish(command, jobId, TaskEventTypes.COMPLETED, Map.of(PayloadKeys.RESULT, resultJson));
  }

  /** Fails the command and its job. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void failed(CommandMessage command, UUID jobId, String errorMessage) {
    failed(command, jobId, errorMessage, () -> {});
  }

  /**
   * Fails the command and its job.
   *
   * @param alsoReport stored in the same transaction
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void failed(CommandMessage command, UUID jobId, String errorMessage, Runnable alsoReport) {
    commandQueue.markFailed(command, errorMessage);
    alsoReport.run();
    publish(
        command,
        jobId,
        TaskEventTypes.FAILED,
        Map.of(PayloadKeys.ERROR_MESSAGE, errorMessage != null ? errorMessage : "unknown"));
  }

  /**
   * Ends a command whose job was cancelled.
   *
   * @param alsoReport stored in the same transaction
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void cancelled(CommandMessage command, UUID jobId, String message, Runnable alsoReport) {
    commandQueue.markFailed(command, message);
    alsoReport.run();
    publish(command, jobId, TaskEventTypes.CANCELLED, Map.of());
  }

  /** Sends a heartbeat for the job at a fixed interval until the result is closed. */
  public KeepAlive keepAlive(CommandMessage command, UUID jobId) {
    ScheduledExecutorService timer =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "job-heartbeat-" + jobId);
              t.setDaemon(true);
              return t;
            });
    timer.scheduleAtFixedRate(
        () -> {
          try {
            transactions.executeWithoutResult(
                tx -> {
                  commandQueue.requireClaim(command);
                  publish(command, jobId, TaskEventTypes.HEARTBEAT, Map.of());
                });
          } catch (Exception e) {
            log.warn("Failed to send heartbeat for job {}: {}", jobId, e.getMessage());
          }
        },
        HEARTBEAT_INTERVAL.toSeconds(),
        HEARTBEAT_INTERVAL.toSeconds(),
        TimeUnit.SECONDS);
    return timer::shutdown;
  }

  private void publish(
      CommandMessage command, UUID jobId, String type, Map<String, Object> details) {
    if (jobId == null) {
      return;
    }
    Map<String, Object> payload = new HashMap<>(details);
    payload.put(PayloadKeys.JOB_ID, jobId.toString());
    taskEventQueue.publishTaskEvent(command.id(), type, payload);
  }

  /** Running heartbeat; closing it stops the heartbeat. */
  @FunctionalInterface
  public interface KeepAlive extends AutoCloseable {
    @Override
    void close();
  }
}
