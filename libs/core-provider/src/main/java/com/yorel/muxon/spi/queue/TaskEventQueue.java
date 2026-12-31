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

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Transport-agnostic port for task status events flowing from the worker back to the orchestrator.
 *
 * <p>OSS: backed by the {@code orchestrator_queue} table (TASK_EVENT category) in {@code
 * DbTaskEventQueue}.
 *
 * <p>Enterprise: replaced by a Kafka implementation in muxon-nexus via
 * {@code @ConditionalOnMissingBean}.
 *
 * <p>Event type constants: {@link TaskEventTypes}
 */
public interface TaskEventQueue {

  /**
   * Publish a task status event (called by the worker after executing a task).
   *
   * @param taskId ID of the task (matches the commandId from CommandQueue)
   * @param eventType e.g. {@code "task.started"}, {@code "task.completed"}, {@code "task.failed"}
   * @param payload additional details (error message, result data, etc.)
   */
  void publishTaskEvent(UUID taskId, String eventType, Map<String, Object> payload);

  /**
   * Poll for pending task events. An event is claimed for one caller, and only after the earlier
   * events of the same job have been handled.
   *
   * @param limit maximum number of events to return
   */
  List<TaskEventMessage> pollTaskEvents(int limit);

  /**
   * Marks an event as processed. Joins the caller's transaction, so that it is stored together with
   * what the event changed.
   *
   * @throws ClaimLostException when another copy has taken the event over
   */
  default void markProcessed(TaskEventMessage event) {
    markProcessed(event.id());
  }

  /**
   * Marks an event as failed with an error description.
   *
   * @throws ClaimLostException when another copy has taken the event over
   */
  default void markFailed(TaskEventMessage event, String error) {
    markFailed(event.id(), error);
  }

  /** For queues whose claims do not expire. */
  default void markProcessed(UUID eventId) {
    throw new UnsupportedOperationException("This queue needs the claimed event");
  }

  /** For queues whose claims do not expire. */
  default void markFailed(UUID eventId, String error) {
    throw new UnsupportedOperationException("This queue needs the claimed event");
  }

  /** Well-known task event type constants. */
  interface TaskEventTypes {
    String STARTED = "task.started";
    String COMPLETED = "task.completed";
    String FAILED = "task.failed";
    String HEARTBEAT = "task.heartbeat";
    String CANCELLED = "task.cancelled";
  }

  /** Keys the orchestrator reads from a task event payload. */
  interface PayloadKeys {
    String JOB_ID = "jobId";
    String ERROR_MESSAGE = "errorMessage";
    String PROGRESS_PERCENTAGE = "progressPercentage";
    String CURRENT_STEP = "currentStep";

    /** The job result as a JSON string. */
    String RESULT = "result";
  }
}
