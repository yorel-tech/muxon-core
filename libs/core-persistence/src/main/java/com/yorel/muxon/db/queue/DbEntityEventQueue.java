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

import com.yorel.muxon.api.enums.QueueCategory;
import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-backed implementation of {@link EntityEventQueue}. Uses the {@code orchestrator_queue}
 * table with {@code ENTITY_EVENT} category.
 */
public class DbEntityEventQueue implements EntityEventQueue {

  private static final String SOURCE = "worker";
  private static final String TASK_ID_KEY = "_taskId";

  private final QueueEntryRepository repository;
  private final QueueClaims claims;

  public DbEntityEventQueue(QueueEntryRepository repository, Duration claimTimeout) {
    this.repository = repository;
    this.claims = new QueueClaims(repository, claimTimeout);
  }

  @Override
  @Transactional
  public void publishEntityEvent(
      EntityType entityType,
      UUID entityId,
      String eventType,
      UUID taskId,
      Map<String, Object> payload) {
    QueueEntryEntity entry = new QueueEntryEntity();
    entry.setQueueType(eventType);
    entry.setQueueCategory(QueueCategory.ENTITY_EVENT);
    entry.setEntityType(com.yorel.muxon.api.enums.EntityType.valueOf(entityType.name()));
    entry.setEntityId(entityId);
    entry.setOrderingKey(QueueEntryMapper.entityKey(entityType, entityId));
    entry.setStatus(QueueStatus.PENDING);

    Map<String, Object> enriched = new HashMap<>(payload != null ? payload : Map.of());
    if (taskId != null) {
      enriched.put(TASK_ID_KEY, taskId.toString());
    }
    entry.setPayload(enriched);
    entry.setActorType("WORKER");
    entry.setSource(SOURCE);
    Instant now = Instant.now();
    entry.setCreatedAt(now);
    entry.setUpdatedAt(now);
    repository.save(entry);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<EntityEventMessage> pollEntityEvents(int limit) {
    return claims.events(QueueCategory.ENTITY_EVENT, limit).stream().map(this::toMessage).toList();
  }

  @Override
  @Transactional
  public void markProcessed(EntityEventMessage event) {
    claims.end(event.id(), event.claimId(), QueueStatus.COMPLETED, null);
  }

  @Override
  @Transactional
  public void markFailed(EntityEventMessage event, String error) {
    claims.end(event.id(), event.claimId(), QueueStatus.FAILED, error);
  }

  private EntityEventMessage toMessage(QueueEntryEntity e) {
    Map<String, Object> payload = e.getPayload() != null ? e.getPayload() : Map.of();
    UUID taskId = null;
    Object rawTaskId = payload.get(TASK_ID_KEY);
    if (rawTaskId != null) {
      try {
        taskId = UUID.fromString(rawTaskId.toString());
      } catch (IllegalArgumentException ignored) {
      }
    }
    EntityType modelType = EntityType.valueOf(e.getEntityType().name());
    return EntityEventMessage.builder()
        .id(e.getId())
        .entityType(modelType)
        .entityId(e.getEntityId())
        .eventType(e.getQueueType())
        .taskId(taskId)
        .payload(payload)
        .source(e.getSource())
        .createdAt(e.getCreatedAt())
        .claimId(e.getClaimId())
        .build();
  }
}
