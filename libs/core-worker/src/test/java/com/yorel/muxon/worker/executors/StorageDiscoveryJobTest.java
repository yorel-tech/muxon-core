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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.ProviderStorageRepository;
import com.yorel.muxon.providers.storage.StorageDiscoveryProvider;
import com.yorel.muxon.providers.storage.StorageDiscoveryProviderRegistry;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.spi.queue.ProviderQueueMetadataKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.PayloadKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import com.yorel.muxon.worker.JobEventPublisher;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;

class StorageDiscoveryJobTest {

  private final UUID jobId = UUID.randomUUID();
  private final UUID commandId = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final CommandQueue commands = mock(CommandQueue.class);
  private final TaskEventQueue taskEvents = mock(TaskEventQueue.class);
  private final ProviderStorageRepository storage = mock(ProviderStorageRepository.class);
  private final ProviderTaskExecutor executor = new ProviderTaskExecutor();

  @BeforeEach
  void setUp() {
    ProviderEntity provider = new ProviderEntity();
    provider.setType(ProviderType.PROXMOX);
    ProviderRepository providers = mock(ProviderRepository.class);
    when(providers.findById(providerId)).thenReturn(Optional.of(provider));

    StorageDiscoveryProvider adapter = mock(StorageDiscoveryProvider.class);
    when(adapter.discoverStorage(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    StorageDiscoveryProviderRegistry registry = mock(StorageDiscoveryProviderRegistry.class);
    when(registry.getProvider("proxmox")).thenReturn(Optional.of(adapter));

    JobEventPublisher publisher = new JobEventPublisher();
    ReflectionTestUtils.setField(publisher, "taskEventQueue", taskEvents);
    ReflectionTestUtils.setField(publisher, "commandQueue", commands);
    ReflectionTestUtils.setField(
        publisher, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "jobEvents", publisher);
    ReflectionTestUtils.setField(executor, "commandQueue", commands);
    ReflectionTestUtils.setField(executor, "providerRepository", providers);
    ReflectionTestUtils.setField(executor, "providerStorageRepository", storage);
    ReflectionTestUtils.setField(executor, "storageDiscoveryProviderRegistry", registry);
    ReflectionTestUtils.setField(executor, "defaultStorageDiscoveryExecutionTimeoutSeconds", 5);
  }

  @Test
  void reportsStartAndCompletionAsEvents() {
    executor.execute(command());

    verify(taskEvents).publishTaskEvent(eq(commandId), eq(TaskEventTypes.STARTED), any());
    verify(taskEvents)
        .publishTaskEvent(
            commandId,
            TaskEventTypes.COMPLETED,
            Map.of(
                PayloadKeys.JOB_ID,
                jobId.toString(),
                PayloadKeys.RESULT,
                "{\"discoveredCount\":0,\"providerId\":\"" + providerId + "\"}"));
    verify(commands).markCompleted(any(CommandMessage.class));
  }

  @Test
  void storageThatCannotBeSavedFailsTheJob() {
    doThrow(new IllegalStateException("cannot save")).when(storage).flush();

    executor.execute(command());

    verify(taskEvents).publishTaskEvent(eq(commandId), eq(TaskEventTypes.FAILED), any());
    verify(taskEvents, never()).publishTaskEvent(any(), eq(TaskEventTypes.COMPLETED), any());
    verify(commands).markFailed(any(CommandMessage.class), eq("cannot save"));
  }

  private CommandMessage command() {
    return CommandMessage.builder()
        .id(commandId)
        .queueType(ProviderQueueCommands.STORAGE_DISCOVERY)
        .entityType(EntityType.PROVIDER)
        .entityId(providerId)
        .payload(Map.of())
        .metadata(Map.of(ProviderQueueMetadataKeys.JOB_ID, jobId.toString()))
        .build();
  }
}
