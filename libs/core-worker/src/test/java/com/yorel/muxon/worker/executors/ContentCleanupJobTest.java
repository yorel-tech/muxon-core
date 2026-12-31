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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.providers.proxmox.ProxmoxLibraryCopies;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;

class ContentCleanupJobTest {

  private final UUID jobId = UUID.randomUUID();
  private final UUID commandId = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final UUID libraryId = UUID.randomUUID();
  private final UUID itemId = UUID.randomUUID();

  private final CommandQueue commands = mock(CommandQueue.class);
  private final TaskEventQueue taskEvents = mock(TaskEventQueue.class);
  private final ProxmoxLibraryCopies copies = mock(ProxmoxLibraryCopies.class);
  private final JobEntity job = new JobEntity();
  private final ContentTaskExecutor executor =
      new ContentTaskExecutor() {
        @Override
        ProxmoxLibraryCopies copiesOn(String endpoint, Map<String, String> credentials) {
          assertEquals("https://pve:8006", endpoint);
          return copies;
        }
      };

  @BeforeEach
  void setUp() {
    ProviderEntity provider = new ProviderEntity();
    provider.setEndpoint("https://pve:8006");
    ProviderRepository providers = mock(ProviderRepository.class);
    when(providers.findById(providerId)).thenReturn(Optional.of(provider));
    job.setStatus(JobStatus.PENDING);
    JobRepository jobs = mock(JobRepository.class);
    when(jobs.findById(jobId)).thenReturn(Optional.of(job));

    JobEventPublisher publisher = new JobEventPublisher();
    ReflectionTestUtils.setField(publisher, "taskEventQueue", taskEvents);
    ReflectionTestUtils.setField(publisher, "commandQueue", commands);
    ReflectionTestUtils.setField(
        publisher, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "jobEvents", publisher);
    ReflectionTestUtils.setField(executor, "commandQueue", commands);
    ReflectionTestUtils.setField(executor, "jobRepository", jobs);
    ReflectionTestUtils.setField(executor, "providerRepository", providers);
  }

  @Test
  void deletesTheCopiesOfTheItemsInTheCommand() {
    when(copies.delete(libraryId, List.of(itemId)))
        .thenReturn(new ProxmoxLibraryCopies.Result(3, List.of("pve1/nfs"), List.of()));

    executor.execute(command());

    ArgumentCaptor<Map<String, Object>> done = ArgumentCaptor.captor();
    verify(taskEvents)
        .publishTaskEvent(eq(commandId), eq(TaskEventTypes.COMPLETED), done.capture());
    assertEquals(
        "{\"libraryId\":\""
            + libraryId
            + "\",\"deletedCount\":3,\"skippedStorages\":[\"pve1/nfs\"]}",
        done.getValue().get(PayloadKeys.RESULT));
    verify(commands).markCompleted(any(CommandMessage.class));
  }

  @Test
  void failsWhenACopyMayBeLeft() {
    when(copies.delete(any(), any()))
        .thenReturn(
            new ProxmoxLibraryCopies.Result(2, List.of(), List.of("node pve2 is not online")));

    executor.execute(command());

    ArgumentCaptor<Map<String, Object>> failed = ArgumentCaptor.captor();
    verify(taskEvents).publishTaskEvent(eq(commandId), eq(TaskEventTypes.FAILED), failed.capture());
    assertTrue(
        failed
            .getValue()
            .get(PayloadKeys.ERROR_MESSAGE)
            .toString()
            .contains("node pve2 is not online"));
    verify(commands).markFailed(any(CommandMessage.class), contains("node pve2 is not online"));
    verify(taskEvents, never()).publishTaskEvent(any(), eq(TaskEventTypes.COMPLETED), any());
  }

  @Test
  void deletesNothingWhenTheJobWasCancelled() {
    job.setStatus(JobStatus.CANCELLED);

    executor.execute(command());

    verifyNoInteractions(copies);
    verify(taskEvents).publishTaskEvent(eq(commandId), eq(TaskEventTypes.CANCELLED), any());
  }

  private CommandMessage command() {
    return CommandMessage.builder()
        .id(commandId)
        .queueType(ProviderQueueCommands.CONTENT_DATACENTER_CLEANUP)
        .entityType(EntityType.PROVIDER)
        .entityId(providerId)
        .payload(Map.of(ProviderQueueMetadataKeys.ITEM_IDS, List.of(itemId.toString())))
        .metadata(
            Map.of(
                ProviderQueueMetadataKeys.JOB_ID, jobId.toString(),
                ProviderQueueMetadataKeys.LIBRARY_ID, libraryId.toString()))
        .build();
  }
}
