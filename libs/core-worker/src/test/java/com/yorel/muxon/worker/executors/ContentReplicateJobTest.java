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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.ProviderStorageEntity;
import com.yorel.muxon.db.repository.ContentItemDistributionRepository;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.ProviderStorageRepository;
import com.yorel.muxon.providers.proxmox.ProxmoxStorageUploader;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.spi.queue.ProviderQueueMetadataKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.PayloadKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import com.yorel.muxon.worker.JobEventPublisher;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;

class ContentReplicateJobTest {

  @TempDir Path artifacts;

  private final UUID jobId = UUID.randomUUID();
  private final UUID commandId = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final UUID libraryId = UUID.randomUUID();
  private final UUID distributionId = UUID.randomUUID();

  private final CommandQueue commands = mock(CommandQueue.class);
  private final TaskEventQueue taskEvents = mock(TaskEventQueue.class);
  private final EntityEventQueue entityEvents = mock(EntityEventQueue.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final ProxmoxStorageUploader uploader = mock(ProxmoxStorageUploader.class);
  private final ContentTaskExecutor executor = new ContentTaskExecutor();
  private final JobEntity job = new JobEntity();

  @BeforeEach
  void setUp() throws IOException {
    ProviderEntity provider = new ProviderEntity();
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint("https://pve:8006");
    ProviderRepository providers = mock(ProviderRepository.class);
    when(providers.findById(providerId)).thenReturn(Optional.of(provider));

    ProviderStorageEntity pool = new ProviderStorageEntity();
    pool.setExternalId("local");
    pool.setNodeId("pve");
    ProviderStorageRepository pools = mock(ProviderStorageRepository.class);
    when(pools.findByProviderIdAndExternalId(providerId, "local")).thenReturn(Optional.of(pool));

    ContentItemRepository items = mock(ContentItemRepository.class);
    List<ContentItemEntity> library = List.of(iso("a.iso"), iso("b.iso"));
    when(items.findByLibraryId(libraryId)).thenReturn(library);

    job.setStatus(JobStatus.PENDING);
    when(jobs.findById(jobId)).thenReturn(Optional.of(job));
    when(uploader.upload(any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn("UPID:pve:1");

    JobEventPublisher publisher = new JobEventPublisher();
    ReflectionTestUtils.setField(publisher, "taskEventQueue", taskEvents);
    ReflectionTestUtils.setField(publisher, "commandQueue", commands);
    ReflectionTestUtils.setField(
        publisher, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "jobEvents", publisher);
    ReflectionTestUtils.setField(executor, "commandQueue", commands);
    ReflectionTestUtils.setField(
        executor, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "entityEventQueue", entityEvents);
    ReflectionTestUtils.setField(executor, "jobRepository", jobs);
    ReflectionTestUtils.setField(executor, "providerRepository", providers);
    ReflectionTestUtils.setField(executor, "providerStorageRepository", pools);
    ReflectionTestUtils.setField(executor, "contentItemRepository", items);
    ReflectionTestUtils.setField(
        executor,
        "contentItemDistributionRepository",
        mock(ContentItemDistributionRepository.class));
    ReflectionTestUtils.setField(executor, "nodeRepository", mock(NodeRepository.class));
    ReflectionTestUtils.setField(executor, "proxmoxStorageUploader", uploader);
  }

  @Test
  void reportsTheJobThroughEventsAndNeverWritesTheJobRow() {
    executor.execute(command());

    InOrder order = inOrder(taskEvents);
    order.verify(taskEvents).publishTaskEvent(eq(commandId), eq(TaskEventTypes.STARTED), any());
    order
        .verify(taskEvents)
        .publishTaskEvent(
            commandId,
            TaskEventTypes.HEARTBEAT,
            Map.of(PayloadKeys.JOB_ID, jobId.toString(), PayloadKeys.PROGRESS_PERCENTAGE, 50));
    ArgumentCaptor<Map<String, Object>> done = ArgumentCaptor.captor();
    order
        .verify(taskEvents)
        .publishTaskEvent(eq(commandId), eq(TaskEventTypes.COMPLETED), done.capture());
    assertTrue(done.getValue().get(PayloadKeys.RESULT).toString().contains("\"uploadCount\":2"));
    verify(entityEvents)
        .publishEntityEvent(
            EntityType.CONTENT_LIBRARY,
            distributionId,
            EntityEventTypes.CL_DISTRIBUTION_PROGRESS,
            commandId,
            Map.of("progressPercent", 50));
    verify(jobs, never()).save(any());
    verify(commands).markCompleted(any(CommandMessage.class));
  }

  @Test
  void progressMovesWhileASingleFileIsBeingSent() throws IOException {
    when(uploader.upload(any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              call.<LongConsumer>getArgument(8).accept(2);
              return "UPID:pve:1";
            });

    executor.execute(command());

    verify(taskEvents)
        .publishTaskEvent(
            commandId,
            TaskEventTypes.HEARTBEAT,
            Map.of(PayloadKeys.JOB_ID, jobId.toString(), PayloadKeys.PROGRESS_PERCENTAGE, 20));
  }

  @Test
  void failureIsReportedWithItsReason() throws IOException {
    when(uploader.upload(any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new IOException("storage is full"));

    executor.execute(command());

    verify(taskEvents)
        .publishTaskEvent(
            commandId,
            TaskEventTypes.FAILED,
            Map.of(
                PayloadKeys.JOB_ID,
                jobId.toString(),
                PayloadKeys.ERROR_MESSAGE,
                "storage is full"));
    verify(commands).markFailed(any(CommandMessage.class), eq("storage is full"));
    verify(jobs, never()).save(any());
  }

  @Test
  void cancelDuringTheUploadSkipsTheRemainingFiles() throws IOException {
    when(uploader.upload(any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              job.setStatus(JobStatus.CANCELLED);
              return "UPID:pve:1";
            });

    executor.execute(command());

    verify(uploader, times(1))
        .upload(any(), any(), any(), any(), any(), any(), any(), any(), any());
    assertCancelled();
  }

  @Test
  void cancelRequestedBeforeTheUploadStartsUploadsNothing() throws IOException {
    job.setCancellationRequested(true);

    executor.execute(command());

    verify(uploader, never()).upload(any(), any(), any(), any(), any(), any(), any(), any(), any());
    verify(taskEvents, never()).publishTaskEvent(any(), eq(TaskEventTypes.STARTED), any());
    assertCancelled();
  }

  private void assertCancelled() {
    verify(taskEvents).publishTaskEvent(eq(commandId), eq(TaskEventTypes.CANCELLED), any());
    verify(taskEvents, never()).publishTaskEvent(any(), eq(TaskEventTypes.COMPLETED), any());
    verify(entityEvents)
        .publishEntityEvent(
            eq(EntityType.CONTENT_LIBRARY),
            eq(distributionId),
            eq(EntityEventTypes.CL_DISTRIBUTION_FAILED),
            eq(commandId),
            any());
    verify(commands).markFailed(any(CommandMessage.class), anyString());
  }

  private ContentItemEntity iso(String name) throws IOException {
    Files.writeString(artifacts.resolve(name), name);
    ContentItemEntity item = new ContentItemEntity();
    item.setId(UUID.randomUUID());
    item.setContentStatus("available");
    item.setContentType("iso");
    item.setProviderRelativePath(name);
    return item;
  }

  private CommandMessage command() {
    return CommandMessage.builder()
        .id(commandId)
        .queueType(ProviderQueueCommands.CONTENT_DATACENTER_REPLICATE)
        .entityType(EntityType.PROVIDER)
        .entityId(providerId)
        .payload(Map.of())
        .metadata(
            Map.of(
                ProviderQueueMetadataKeys.JOB_ID, jobId.toString(),
                ProviderQueueMetadataKeys.LIBRARY_ID, libraryId.toString(),
                ProviderQueueMetadataKeys.DATACENTER_ID, UUID.randomUUID().toString(),
                ProviderQueueMetadataKeys.DISTRIBUTION_ID, distributionId.toString(),
                ProviderQueueMetadataKeys.ARTIFACT_ROOT, artifacts.toString(),
                ProviderQueueMetadataKeys.STORAGE_POOL_IDS, "local"))
        .build();
  }
}
