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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.queue.DbCommandQueue;
import com.yorel.muxon.db.queue.QueueEntryMapper;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.spi.queue.ClaimLostException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DbCommandQueueTest {

  private final QueueEntryRepository repository = mock(QueueEntryRepository.class);
  private final DbCommandQueue queue = new DbCommandQueue(repository, Duration.ofSeconds(120));
  private final UUID entityId = UUID.randomUUID();

  @Test
  void claimsOnlyCommandsOfTheTypeForTheClaimTimeout() {
    QueueEntryEntity entry = QueueEntryMapper.toQueueEntry(claimed(EntityType.CONTENT_LIBRARY));
    when(repository.claimCommands(any(), any(), any(), anyLong(), eq(5))).thenReturn(1);
    when(repository.findByClaimIdOrderBySeqAsc(any())).thenReturn(List.of(entry));

    assertEquals(1, queue.pollCommands(EntityType.CONTENT_LIBRARY, 5).size());

    verify(repository).claimCommands(eq("COMMAND"), eq("CONTENT_LIBRARY"), any(), eq(120L), eq(5));
  }

  @Test
  void readsNothingWhenNothingWasClaimed() {
    assertTrue(queue.pollCommands(EntityType.VM, 5).isEmpty());
    verify(repository, never()).findByClaimIdOrderBySeqAsc(any());
  }

  @Test
  void aWorkerThatLostItsClaimCannotEndTheCommand() {
    CommandMessage command = claimed(EntityType.VM);
    when(repository.findClaimedForUpdate(any(), any())).thenReturn(Optional.empty());

    assertThrows(ClaimLostException.class, () -> queue.markCompleted(command));
    assertThrows(ClaimLostException.class, () -> queue.markFailed(command, "boom"));
    assertThrows(ClaimLostException.class, () -> queue.completeWithPayload(command, Map.of()));
    assertThrows(ClaimLostException.class, () -> queue.requireClaim(command));
    assertThrows(ClaimLostException.class, () -> queue.saveCheckpoint(command, Map.of()));
    assertFalse(queue.renewClaim(command));
  }

  @Test
  void theHolderOfTheClaimEndsTheCommand() {
    CommandMessage command = claimed(EntityType.VM);
    when(repository.end(any(), any(), any(), any(), any())).thenReturn(1);

    queue.markFailed(command, "boom");

    verify(repository)
        .end(eq(command.id()), eq(command.claimId()), eq(QueueStatus.FAILED), eq("boom"), any());
  }

  @Test
  void commandsForOneVmSubnetOrVpcWaitForEachOther() {
    assertEquals("VM:" + entityId, keyOf(EntityType.VM, "VM_START_COMMAND"));
    assertEquals("SUBNET:" + entityId, keyOf(EntityType.SUBNET, "SUBNET_CREATE"));
    assertEquals("VPC:" + entityId, keyOf(EntityType.VPC, "EDGE_APPLY"));
  }

  @Test
  void copiesOfOneProviderWaitForEachOtherAndHoldUpNothingElse() {
    String copy = keyOf(EntityType.PROVIDER, ProviderQueueCommands.CONTENT_DATACENTER_REPLICATE);

    assertEquals("COPY:" + entityId, copy);
    assertEquals(
        copy, keyOf(EntityType.PROVIDER, ProviderQueueCommands.CONTENT_DATACENTER_CLEANUP));
    assertEquals(null, keyOf(EntityType.PROVIDER, ProviderQueueCommands.INVENTORY_SYNC));
  }

  private String keyOf(EntityType type, String queueType) {
    return QueueEntryMapper.toQueueEntry(
            CommandMessage.builder()
                .queueType(queueType)
                .entityType(type)
                .entityId(entityId)
                .build())
        .getOrderingKey();
  }

  private CommandMessage claimed(EntityType type) {
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .claimId(UUID.randomUUID())
        .queueType("X")
        .entityType(type)
        .entityId(entityId)
        .build();
  }
}
