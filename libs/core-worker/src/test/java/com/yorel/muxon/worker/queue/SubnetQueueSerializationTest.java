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
package com.yorel.muxon.worker.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.queue.QueueEntryMapper;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies SUBNET queue commands survive the {@link QueueEntryEntity} serialization round trip with
 * payload, metadata, and routing fields intact.
 */
class SubnetQueueSerializationTest {

  private static CommandMessage provisionCommand() {
    UUID subnetId = UUID.randomUUID();
    UUID fabricId = UUID.randomUUID();
    UUID providerId = UUID.randomUUID();
    Map<String, Object> payload = new HashMap<>();
    payload.put(NetworkQueuePayloadKeys.SUBNET_ID, subnetId.toString());
    payload.put(NetworkQueuePayloadKeys.ATTEMPT, 1);
    payload.put(NetworkQueuePayloadKeys.FABRIC_NETWORK_ID, fabricId.toString());
    payload.put(NetworkQueuePayloadKeys.PROVIDER_ID, providerId.toString());
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .queueType(NetworkQueueCommands.SUBNET_PROVISION)
        .entityType(EntityType.SUBNET)
        .entityId(subnetId)
        .payload(payload)
        .metadata(Map.of("retryAfterSeconds", "5"))
        .source("core-services")
        .actorType("SYSTEM")
        .actorService("subnet-service")
        .createdAt(Instant.parse("2026-06-01T00:00:00Z"))
        .correlationId("corr-1")
        .build();
  }

  @Test
  void provisionCommandRoundTripsThroughQueueEntry() {
    CommandMessage original = provisionCommand();

    QueueEntryEntity stored = QueueEntryMapper.toQueueEntry(original);
    CommandMessage revived = QueueEntryMapper.toCommandMessage(stored);

    assertEquals(original.id(), revived.id());
    assertEquals(NetworkQueueCommands.SUBNET_PROVISION, revived.queueType());
    assertEquals(EntityType.SUBNET, revived.entityType());
    assertEquals(original.entityId(), revived.entityId());
    assertEquals(original.payload(), revived.payload());
    assertEquals(original.metadata(), revived.metadata());
    assertEquals("core-services", revived.source());
    assertEquals("corr-1", revived.correlationId());
    assertEquals(
        original.payload().get(NetworkQueuePayloadKeys.SUBNET_ID),
        revived.payload().get(NetworkQueuePayloadKeys.SUBNET_ID));
  }

  @Test
  void deleteCommandRoundTripsThroughQueueEntry() {
    UUID subnetId = UUID.randomUUID();
    CommandMessage original =
        CommandMessage.builder()
            .id(UUID.randomUUID())
            .queueType(NetworkQueueCommands.SUBNET_DELETE)
            .entityType(EntityType.SUBNET)
            .entityId(subnetId)
            .payload(
                Map.of(
                    NetworkQueuePayloadKeys.SUBNET_ID,
                    subnetId.toString(),
                    NetworkQueuePayloadKeys.ATTEMPT,
                    2))
            .metadata(Map.of())
            .source("core-services")
            .actorType("SYSTEM")
            .actorService("subnet-service")
            .createdAt(Instant.now())
            .build();

    CommandMessage revived =
        QueueEntryMapper.toCommandMessage(QueueEntryMapper.toQueueEntry(original));

    assertEquals(NetworkQueueCommands.SUBNET_DELETE, revived.queueType());
    assertEquals(EntityType.SUBNET, revived.entityType());
    assertEquals(2, revived.payload().get(NetworkQueuePayloadKeys.ATTEMPT));
  }

  @Test
  void nullEntriesMapToNull() {
    assertNull(QueueEntryMapper.toCommandMessage(null));
    assertNull(QueueEntryMapper.toQueueEntry(null));
  }
}
