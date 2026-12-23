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
package com.yorel.muxon.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.ContentLibraryDistributionEntity;
import com.yorel.muxon.db.repository.ContentItemDistributionRepository;
import com.yorel.muxon.db.repository.ContentLibraryDistributionRepository;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ContentLibraryEntityEventHandlerTest {

  private final UUID distributionId = UUID.randomUUID();
  private final ContentLibraryDistributionEntity distribution =
      new ContentLibraryDistributionEntity();
  private final ContentItemDistributionRepository items =
      mock(ContentItemDistributionRepository.class);
  private final ContentLibraryEntityEventHandler handler = new ContentLibraryEntityEventHandler();

  @BeforeEach
  void setUp() {
    ContentLibraryDistributionRepository distributions =
        mock(ContentLibraryDistributionRepository.class);
    when(distributions.findById(distributionId)).thenReturn(Optional.of(distribution));
    ReflectionTestUtils.setField(handler, "distributionRepository", distributions);
    ReflectionTestUtils.setField(handler, "itemDistributionRepository", items);
    distribution.setReplicateStatus("replicating");
  }

  @Test
  void progressEventMovesTheDistribution() {
    handler.onProgress(
        event(EntityEventTypes.CL_DISTRIBUTION_PROGRESS, Map.of("progressPercent", 42)));

    assertEquals(42, distribution.getProgressPercent());
  }

  @Test
  void progressAfterTheEndIsIgnored() {
    distribution.setReplicateStatus("available");
    distribution.setProgressPercent(100);

    handler.onProgress(
        event(EntityEventTypes.CL_DISTRIBUTION_PROGRESS, Map.of("progressPercent", 42)));

    assertEquals(100, distribution.getProgressPercent());
  }

  @Test
  void finishedSmallItemDoesNotCountAsHalfOfTheLibrary() {
    UUID itemId = UUID.randomUUID();
    when(items.findByDistributionIdAndContentItemId(distributionId, itemId))
        .thenReturn(Optional.empty());
    when(items.countByDistributionId(distributionId)).thenReturn(2L);
    when(items.countByDistributionIdAndStatus(distributionId, "READY")).thenReturn(1L);

    handler.onItemUpdated(
        event(
            EntityEventTypes.CL_DISTRIBUTION_ITEM_UPDATED,
            Map.of("contentItemId", itemId.toString(), "status", "READY", "progressPercent", 3)));

    assertEquals(3, distribution.getProgressPercent());
  }

  private EntityEventMessage event(String type, Map<String, Object> payload) {
    return EntityEventMessage.builder()
        .id(UUID.randomUUID())
        .entityType(EntityType.CONTENT_LIBRARY)
        .entityId(distributionId)
        .eventType(type)
        .payload(payload)
        .build();
  }
}
