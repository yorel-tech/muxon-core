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
package com.yorel.muxon.db.queue;

import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.QueueCategory;
import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.spi.queue.TaskEventMessage;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-backed implementation of {@link TaskEventQueue}. Uses the {@code orchestrator_queue}
 * table with {@code TASK_EVENT} category. The entity_id column stores the task ID for this
 * category.
 */
public class DbTaskEventQueue implements TaskEventQueue {

  private static final String SOURCE = "worker";

  private final QueueEntryRepository repository;
  private final QueueClaims claims;

  public DbTaskEventQueue(QueueEntryRepository repository, Duration claimTimeout) {
    this.repository = repository;
    this.claims = new QueueClaims(repository, claimTimeout);
  }

  @Override
  @Transactional
  public void publishTaskEvent(UUID taskId, String eventType, Map<String, Object> payload) {
    QueueEntryEntity entry = new QueueEntryEntity();
    entry.setQueueType(eventType);
    entry.setQueueCategory(QueueCategory.TASK_EVENT);
    // Reuse entity_id to store taskId; entity_type is a required column — use a sentinel
    entry.setEntityType(
        EntityType.valueOf("VM")); // placeholder; actual lookup is by taskId in payload
    entry.setEntityId(taskId);
    entry.setStatus(QueueStatus.PENDING);
    entry.setPayload(payload != null ? payload : Map.of());
    Object jobId = entry.getPayload().get(PayloadKeys.JOB_ID);
    entry.setOrderingKey("JOB:" + (jobId != null ? jobId : taskId));
    entry.setActorType("WORKER");
    entry.setSource(SOURCE);
    Instant now = Instant.now();
    entry.setCreatedAt(now);
    entry.setUpdatedAt(now);
    repository.save(entry);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<TaskEventMessage> pollTaskEvents(int limit) {
    return claims.events(QueueCategory.TASK_EVENT, limit).stream().map(this::toMessage).toList();
  }

  @Override
  @Transactional
  public void markProcessed(TaskEventMessage event) {
    claims.end(event.id(), event.claimId(), QueueStatus.COMPLETED, null);
  }

  @Override
  @Transactional
  public void markFailed(TaskEventMessage event, String error) {
    claims.end(event.id(), event.claimId(), QueueStatus.FAILED, error);
  }

  private TaskEventMessage toMessage(QueueEntryEntity e) {
    return TaskEventMessage.builder()
        .id(e.getId())
        .taskId(e.getEntityId()) // entity_id holds the taskId
        .eventType(e.getQueueType())
        .payload(e.getPayload() != null ? e.getPayload() : Map.of())
        .source(e.getSource())
        .createdAt(e.getCreatedAt())
        .claimId(e.getClaimId())
        .build();
  }
}
