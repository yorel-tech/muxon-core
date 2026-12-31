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
package com.yorel.muxon.orch.orch;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.spi.queue.TaskEventMessage;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.PayloadKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Polls the {@link TaskEventQueue} and updates Job status accordingly.
 *
 * <p>This is the only component that writes to the {@code job} table in response to task events.
 * The worker never writes to the job table directly.
 */
@Service
public class TaskEventProcessor {

  private static final Logger log = LoggerFactory.getLogger(TaskEventProcessor.class);
  private static final int POLL_BATCH = 50;

  @Autowired private TaskEventQueue taskEventQueue;

  @Autowired private JobRepository jobRepository;

  @Autowired private TransactionOperations transactions;

  /** Each poll returns the next event of each job, so it polls until none is left. */
  @Scheduled(fixedDelay = 2000)
  public void processTaskEvents() {
    List<TaskEventMessage> events;
    while (!(events = taskEventQueue.pollTaskEvents(POLL_BATCH)).isEmpty()) {
      log.debug("Processing {} task event(s)", events.size());
      events.forEach(this::process);
    }
  }

  private void process(TaskEventMessage event) {
    try {
      transactions.executeWithoutResult(
          tx -> {
            handle(event);
            taskEventQueue.markProcessed(event);
          });
    } catch (Exception ex) {
      try {
        Interruptions.rethrow(ex);
        log.error("Failed to process task event {}: {}", event.id(), ex.getMessage(), ex);
        taskEventQueue.markFailed(event, ex.getMessage());
      } catch (RuntimeException interruption) {
        log.warn(
            "Task event {} is left for another attempt: {}", event.id(), interruption.getMessage());
      }
    }
  }

  private void handle(TaskEventMessage event) {
    UUID jobId = extractJobId(event.payload());
    if (jobId == null) {
      log.warn("Task event {} has no jobId in payload — skipping job update", event.id());
      return;
    }

    JobEntity job = jobRepository.findByIdForUpdate(jobId).orElse(null);
    if (job == null) {
      log.warn("Job {} not found for task event {} — skipping", jobId, event.id());
      return;
    }

    if (job.getStatus() == JobStatus.CANCELLED) {
      log.debug("Job {} is cancelled — ignoring {}", jobId, event.eventType());
      return;
    }

    // Use the time the worker reported, not the time of this poll. A short task can start and end
    // between two polls, and would otherwise appear to take no time.
    switch (event.eventType()) {
      case TaskEventTypes.STARTED -> {
        if (job.getStatus() == JobStatus.PENDING || isRetry(job, event)) {
          job.setStatus(JobStatus.RUNNING);
          job.setStartedAt(event.createdAt());
          job.setCompletedAt(null);
          job.setErrorMessage(null);
          // Only a worker that sends heartbeats is expected to keep sending them.
          job.setLastHeartbeatAt(null);
          job.setCurrentStep(text(event, PayloadKeys.CURRENT_STEP));
          log.info("Job {} started via task event", jobId);
        }
      }
      case TaskEventTypes.COMPLETED -> {
        job.setStatus(JobStatus.COMPLETED);
        job.setCompletedAt(event.createdAt());
        job.setProgressPercentage(100);
        job.setCurrentStep(null);
        // The job may have been failed as stalled while the worker was still busy.
        job.setErrorMessage(null);
        String result = text(event, PayloadKeys.RESULT);
        if (result != null) {
          job.setResult(result);
        }
        log.info("Job {} completed via task event", jobId);
      }
      case TaskEventTypes.FAILED -> {
        job.setStatus(JobStatus.FAILED);
        job.setCompletedAt(event.createdAt());
        job.setCurrentStep(null);
        Object errMsg = event.payload().get(PayloadKeys.ERROR_MESSAGE);
        if (errMsg != null) {
          job.setErrorMessage(errMsg.toString());
        }
        log.info("Job {} failed via task event: {}", jobId, errMsg);
      }
      case TaskEventTypes.CANCELLED -> {
        job.setStatus(JobStatus.CANCELLED);
        job.setCompletedAt(event.createdAt());
        job.setCurrentStep(null);
        log.info("Job {} cancelled via task event", jobId);
      }
      case TaskEventTypes.HEARTBEAT -> {
        if (job.getStatus() != JobStatus.RUNNING) {
          return;
        }
        job.setLastHeartbeatAt(Instant.now());
        Object pct = event.payload().get(PayloadKeys.PROGRESS_PERCENTAGE);
        if (pct instanceof Number n) {
          job.setProgressPercentage(n.intValue());
        }
        String step = text(event, PayloadKeys.CURRENT_STEP);
        if (step != null) {
          job.setCurrentStep(step);
        }
      }
      default -> log.debug("Unhandled task event type '{}' for job {}", event.eventType(), jobId);
    }

    jobRepository.save(job);
  }

  /** A command whose worker died is claimed again later, by which time its job has been failed. */
  private static boolean isRetry(JobEntity job, TaskEventMessage event) {
    return job.getStatus() == JobStatus.FAILED
        && job.getCompletedAt() != null
        && event.createdAt().isAfter(job.getCompletedAt());
  }

  private static String text(TaskEventMessage event, String key) {
    Object value = event.payload().get(key);
    return value != null ? value.toString() : null;
  }

  private UUID extractJobId(Map<String, Object> payload) {
    Object raw = payload.get(PayloadKeys.JOB_ID);
    if (raw == null) {
      return null;
    }
    try {
      return UUID.fromString(raw.toString());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
