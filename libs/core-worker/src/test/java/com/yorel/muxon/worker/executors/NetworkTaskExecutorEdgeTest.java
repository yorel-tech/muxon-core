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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.NetworkOperationEntity;
import com.yorel.muxon.db.repository.NetworkOperationRepository;
import com.yorel.muxon.providers.network.EdgeReconcileQueue;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import com.yorel.muxon.worker.edge.EdgeStateReconciler;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** An edge command is finished only when the edge node has the state. */
class NetworkTaskExecutorEdgeTest {

  private final UUID vpcId = UUID.randomUUID();
  private final UUID commandId = UUID.randomUUID();
  private final CommandQueue queue = mock(CommandQueue.class);
  private final NetworkOperationRepository operations = mock(NetworkOperationRepository.class);
  private final EdgeStateReconciler reconciler = mock(EdgeStateReconciler.class);
  private final NetworkTaskExecutor executor =
      new NetworkTaskExecutor(
          null,
          operations,
          queue,
          null,
          null,
          null,
          (NetworkTaskExecutor.NetworkProviderResolver) null);

  @BeforeEach
  void setUp() {
    executor.setEdgeStateReconciler(reconciler);
    when(operations.findFirstByResourceTypeAndResourceIdOrderByCreatedAtDesc("VPC", vpcId))
        .thenReturn(Optional.empty());
  }

  @Test
  void successIsRecordedAndCompletesTheCommand() {
    when(reconciler.reconcile(vpcId)).thenReturn(true);
    executor.execute(command(1));
    verify(queue).markCompleted(any(CommandMessage.class));
    assertEquals("SUCCEEDED", recorded().getStatus());
  }

  @Test
  void anUnreachableAgentIsRetriedForTheSameVpc() {
    when(reconciler.reconcile(vpcId))
        .thenThrow(new NetworkProviderException(ProviderErrorCategory.UNAVAILABLE, "down"));
    executor.execute(command(2));
    ArgumentCaptor<CommandMessage> next = ArgumentCaptor.forClass(CommandMessage.class);
    verify(queue).sendCommand(next.capture());
    assertEquals(EntityType.VPC, next.getValue().entityType());
    assertEquals(vpcId, next.getValue().entityId());
    assertEquals(3, next.getValue().payload().get(NetworkQueuePayloadKeys.ATTEMPT));
    assertEquals("RETRYING", recorded().getStatus());
    verify(reconciler, never()).markFailed(any());
  }

  @Test
  void theLastFailureMarksWaitingResources() {
    when(reconciler.reconcile(vpcId))
        .thenThrow(new NetworkProviderException(ProviderErrorCategory.UNAVAILABLE, "down"));
    executor.execute(command(NetworkRetryPolicy.MAX_ATTEMPTS));
    verify(reconciler).markFailed(vpcId);
    verify(queue).markFailed(any(CommandMessage.class), contains("down"));
    verify(queue, never()).sendCommand(any());
  }

  @Test
  void aRepeatedLastingFailureIsRecordedOnce() {
    NetworkOperationEntity last = new NetworkOperationEntity();
    last.setStatus("FAILED");
    last.setErrorMessage("not supported");
    when(operations.findFirstByResourceTypeAndResourceIdOrderByCreatedAtDesc("VPC", vpcId))
        .thenReturn(Optional.of(last));
    when(reconciler.reconcile(vpcId))
        .thenThrow(
            new NetworkProviderException(ProviderErrorCategory.UNSUPPORTED, "not supported"));
    executor.execute(command(1));
    verify(operations, never()).save(any());
    verify(queue).markFailed(any(CommandMessage.class), eq("not supported"));
  }

  private NetworkOperationEntity recorded() {
    ArgumentCaptor<NetworkOperationEntity> row =
        ArgumentCaptor.forClass(NetworkOperationEntity.class);
    verify(operations).save(row.capture());
    assertEquals("VPC", row.getValue().getResourceType());
    assertEquals(vpcId, row.getValue().getResourceId());
    return row.getValue();
  }

  private CommandMessage command(int attempt) {
    CommandMessage base = EdgeReconcileQueue.command(vpcId);
    return CommandMessage.builder()
        .id(commandId)
        .queueType(base.queueType())
        .entityType(base.entityType())
        .entityId(vpcId)
        .payload(Map.of(NetworkQueuePayloadKeys.ATTEMPT, attempt))
        .metadata(Map.of())
        .source("test")
        .build();
  }
}
