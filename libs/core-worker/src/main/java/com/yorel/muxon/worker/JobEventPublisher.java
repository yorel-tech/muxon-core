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

/**
 * Reports what a worker is doing on a job. Workers never write job rows: the orchestrator applies
 * these events.
 *
 * <p>Except for {@link #completed}, each event commits on its own, so it is visible while the
 * caller's transaction is still open and survives if that transaction rolls back.
 */
@Component
public class JobEventPublisher {

  /** Must stay well below {@code muxon.tasks.stale-threshold}, after which a job is failed. */
  static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(60);

  private static final Logger log = LoggerFactory.getLogger(JobEventPublisher.class);

  @Autowired private TaskEventQueue taskEventQueue;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void started(UUID commandId, UUID jobId, String currentStep) {
    publish(
        commandId, jobId, TaskEventTypes.STARTED, Map.of(PayloadKeys.CURRENT_STEP, currentStep));
  }

  /** Names the step the job is on. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void step(UUID commandId, UUID jobId, String currentStep) {
    publish(
        commandId, jobId, TaskEventTypes.HEARTBEAT, Map.of(PayloadKeys.CURRENT_STEP, currentStep));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void progress(UUID commandId, UUID jobId, int percentage) {
    publish(
        commandId,
        jobId,
        TaskEventTypes.HEARTBEAT,
        Map.of(PayloadKeys.PROGRESS_PERCENTAGE, percentage));
  }

  /**
   * Joins the caller's transaction, so a job is only reported complete if its results are saved.
   *
   * @param resultJson the job result as a JSON object
   */
  @Transactional
  public void completed(UUID commandId, UUID jobId, String resultJson) {
    publish(commandId, jobId, TaskEventTypes.COMPLETED, Map.of(PayloadKeys.RESULT, resultJson));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void failed(UUID commandId, UUID jobId, String errorMessage) {
    publish(
        commandId,
        jobId,
        TaskEventTypes.FAILED,
        Map.of(PayloadKeys.ERROR_MESSAGE, errorMessage != null ? errorMessage : "unknown"));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void cancelled(UUID commandId, UUID jobId) {
    publish(commandId, jobId, TaskEventTypes.CANCELLED, Map.of());
  }

  /** Sends a heartbeat for the job at a fixed interval until the result is closed. */
  public KeepAlive keepAlive(UUID commandId, UUID jobId) {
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
            publish(commandId, jobId, TaskEventTypes.HEARTBEAT, Map.of());
          } catch (Exception e) {
            log.warn("Failed to send heartbeat for job {}: {}", jobId, e.getMessage());
          }
        },
        HEARTBEAT_INTERVAL.toSeconds(),
        HEARTBEAT_INTERVAL.toSeconds(),
        TimeUnit.SECONDS);
    return timer::shutdown;
  }

  private void publish(UUID commandId, UUID jobId, String type, Map<String, Object> details) {
    if (jobId == null) {
      return;
    }
    Map<String, Object> payload = new HashMap<>(details);
    payload.put(PayloadKeys.JOB_ID, jobId.toString());
    taskEventQueue.publishTaskEvent(commandId, type, payload);
  }

  /** Running heartbeat; closing it stops the heartbeat. */
  @FunctionalInterface
  public interface KeepAlive extends AutoCloseable {
    @Override
    void close();
  }
}
