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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.spi.queue.TaskEventMessage;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.PayloadKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;

class TaskEventProcessorTest {

  private static final Instant STARTED = Instant.parse("2026-12-23T10:00:00Z");
  private static final Instant ENDED = Instant.parse("2026-12-23T10:00:01.500Z");

  private final TaskEventQueue queue = mock(TaskEventQueue.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final TaskEventProcessor processor = new TaskEventProcessor();
  private final JobEntity job = new JobEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(processor, "taskEventQueue", queue);
    ReflectionTestUtils.setField(processor, "jobRepository", jobs);
    ReflectionTestUtils.setField(
        processor, "transactions", TransactionOperations.withoutTransaction());
    job.setId(UUID.randomUUID());
    job.setJobType(JobType.VM_START);
    job.setTargetEntityType(EntityType.VM);
    job.setTargetEntityId(UUID.randomUUID());
    when(jobs.findByIdForUpdate(job.getId())).thenReturn(Optional.of(job));
  }

  @Test
  void jobKeepsTheTimesTheWorkerReportedWhenOnePollReadsBothEvents() {
    process(event(TaskEventTypes.STARTED, STARTED), event(TaskEventTypes.COMPLETED, ENDED));

    assertEquals(JobStatus.COMPLETED, job.getStatus());
    assertEquals(STARTED, job.getStartedAt());
    assertEquals(ENDED, job.getCompletedAt());
  }

  @Test
  void failedJobKeepsTheTimeTheWorkerReported() {
    process(event(TaskEventTypes.STARTED, STARTED), event(TaskEventTypes.FAILED, ENDED));

    assertEquals(JobStatus.FAILED, job.getStatus());
    assertEquals(ENDED, job.getCompletedAt());
  }

  @Test
  void responseCarriesTheJobTypeAndLeavesUnsetTimesEmpty() {
    JobResponse pending = JobService.toResponse(job);
    assertEquals("VM_START", pending.getJobType());
    assertEquals("", pending.getStartedAt());
    assertEquals("", pending.getCompletedAt());

    process(event(TaskEventTypes.STARTED, STARTED), event(TaskEventTypes.COMPLETED, ENDED));

    JobResponse done = JobService.toResponse(job);
    assertEquals(STARTED.toString(), done.getStartedAt());
    assertEquals(ENDED.toString(), done.getCompletedAt());
  }

  @Test
  void heartbeatUpdatesProgressAndStepOfARunningJob() {
    process(
        event(TaskEventTypes.STARTED, STARTED),
        event(
            TaskEventTypes.HEARTBEAT,
            STARTED,
            Map.of(PayloadKeys.PROGRESS_PERCENTAGE, 40, PayloadKeys.CURRENT_STEP, "Uploading")));

    assertEquals(40, job.getProgressPercentage());
    assertEquals("Uploading", job.getCurrentStep());
    assertEquals(40, JobService.toResponse(job).getProgressPercentage());
    assertEquals("Uploading", JobService.toResponse(job).getCurrentStep());
    assertNotNull(job.getLastHeartbeatAt());
  }

  @Test
  void jobThatSendsNoHeartbeatsIsNotWatchedForThem() {
    process(event(TaskEventTypes.STARTED, STARTED));

    assertNull(job.getLastHeartbeatAt());
  }

  @Test
  void cancelledJobStaysCancelledWhateverTheWorkerReportsLater() {
    process(event(TaskEventTypes.STARTED, STARTED));
    job.setStatus(JobStatus.CANCELLED);

    process(event(TaskEventTypes.HEARTBEAT, ENDED), event(TaskEventTypes.COMPLETED, ENDED));

    assertEquals(JobStatus.CANCELLED, job.getStatus());
  }

  @Test
  void workerThatStopsForACancelRequestMarksTheJobCancelled() {
    process(event(TaskEventTypes.STARTED, STARTED), event(TaskEventTypes.CANCELLED, ENDED));

    assertEquals(JobStatus.CANCELLED, job.getStatus());
    assertEquals(ENDED, job.getCompletedAt());
  }

  @Test
  void retriedCommandRevivesItsFailedJobAndStoresTheResult() {
    job.setStatus(JobStatus.FAILED);
    job.setCompletedAt(STARTED.minusSeconds(60));
    job.setErrorMessage("Task stalled");

    process(event(TaskEventTypes.STARTED, STARTED));
    assertEquals(JobStatus.RUNNING, job.getStatus());
    assertNull(job.getErrorMessage());

    process(event(TaskEventTypes.COMPLETED, ENDED, Map.of(PayloadKeys.RESULT, "{}")));
    assertEquals(JobStatus.COMPLETED, job.getStatus());
    assertEquals("{}", job.getResult());
  }

  @Test
  void lateStartedEventDoesNotReviveAFailedJob() {
    process(event(TaskEventTypes.FAILED, ENDED), event(TaskEventTypes.STARTED, STARTED));

    assertEquals(JobStatus.FAILED, job.getStatus());
  }

  private void process(TaskEventMessage... events) {
    when(queue.pollTaskEvents(anyInt())).thenReturn(List.of(events), List.of());
    processor.processTaskEvents();
  }

  private TaskEventMessage event(String type, Instant at) {
    return event(type, at, Map.of());
  }

  private TaskEventMessage event(String type, Instant at, Map<String, Object> details) {
    Map<String, Object> payload = new HashMap<>(details);
    payload.put(PayloadKeys.JOB_ID, job.getId().toString());
    return TaskEventMessage.builder()
        .id(UUID.randomUUID())
        .taskId(UUID.randomUUID())
        .eventType(type)
        .payload(payload)
        .createdAt(at)
        .build();
  }
}
