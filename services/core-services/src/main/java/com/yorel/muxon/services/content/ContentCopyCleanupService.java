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
package com.yorel.muxon.services.content;

import com.yorel.muxon.api.dto.TaskCreateRequest;
import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryDistributionEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryDistributionRepository;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.services.task.TaskOrchestrationService;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.spi.queue.ProviderQueueMetadataKeys;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Queues the removal of the copies that replication put on Proxmox storage. Call it in the
 * transaction that deletes the library, item or distribution, before their rows are deleted.
 */
@Service
public class ContentCopyCleanupService {

  private static final Logger log = LoggerFactory.getLogger(ContentCopyCleanupService.class);

  /** Counted from when the job is queued, and it can wait for a library upload to finish. */
  private static final int JOB_TIMEOUT_SECONDS = 24 * 3600;

  /** A distribution that was published but never replicated, so there are no copies. */
  private static final String NEVER_REPLICATED = "pending";

  private final ContentItemRepository contentItemRepository;
  private final ContentLibraryDistributionRepository distributionRepository;
  private final DatacenterRepository datacenterRepository;
  private final VmRepository vmRepository;
  private final TaskOrchestrationService taskOrchestrationService;
  private final CommandQueue commandQueue;

  public ContentCopyCleanupService(
      ContentItemRepository contentItemRepository,
      ContentLibraryDistributionRepository distributionRepository,
      DatacenterRepository datacenterRepository,
      VmRepository vmRepository,
      TaskOrchestrationService taskOrchestrationService,
      CommandQueue commandQueue) {
    this.contentItemRepository = contentItemRepository;
    this.distributionRepository = distributionRepository;
    this.datacenterRepository = datacenterRepository;
    this.vmRepository = vmRepository;
    this.taskOrchestrationService = taskOrchestrationService;
    this.commandQueue = commandQueue;
  }

  /**
   * Removes the copies of every item in a library.
   *
   * @throws IllegalStateException if a VM still has one of the ISOs in a drive
   */
  @Transactional
  public void removeLibraryCopies(UUID libraryId) {
    remove(libraryId, itemIds(libraryId), providersHolding(replicated(libraryId)));
  }

  /**
   * Removes the copies of one item.
   *
   * @throws IllegalStateException if a VM still has the ISO in a drive
   */
  @Transactional
  public void removeItemCopies(ContentItemEntity item) {
    UUID libraryId = item.getLibraryId();
    remove(libraryId, List.of(item.getId()), providersHolding(replicated(libraryId)));
  }

  /**
   * Removes the copies made for one distribution. Datacenters of the same provider share the
   * copies, so they stay while the library is published to another one.
   *
   * @throws IllegalStateException if a VM still has one of the ISOs in a drive
   */
  @Transactional
  public void removeDistributionCopies(ContentLibraryDistributionEntity distribution) {
    if (NEVER_REPLICATED.equals(distribution.getReplicateStatus())) {
      return;
    }
    UUID libraryId = distribution.getLibraryId();
    Set<UUID> providers = providersHolding(List.of(distribution));
    providers.removeAll(
        providersHolding(
            replicated(libraryId).stream()
                .filter(other -> !other.getId().equals(distribution.getId()))
                .toList()));
    remove(libraryId, itemIds(libraryId), providers);
  }

  private void remove(UUID libraryId, List<UUID> itemIds, Set<UUID> providerIds) {
    if (itemIds.isEmpty() || providerIds.isEmpty()) {
      return;
    }
    List<String> ids = itemIds.stream().map(UUID::toString).toList();
    // Proxmox deletes an ISO that is in a drive, and the VM then no longer starts.
    List<String> vms = vmRepository.findNamesWithIsoAttached(ids, providerIds);
    if (!vms.isEmpty()) {
      throw new IllegalStateException(
          "Eject the ISO from these VMs first: " + String.join(", ", vms));
    }
    providerIds.forEach(providerId -> enqueue(libraryId, ids, providerId));
  }

  private void enqueue(UUID libraryId, List<String> itemIds, UUID providerId) {
    TaskCreateRequest request = new TaskCreateRequest();
    request.setOperation(JobType.CONTENT_DATACENTER_CLEANUP);
    // Not the library: it no longer exists when someone looks at the job.
    request.setEntityType(EntityType.PROVIDER);
    request.setEntityId(providerId);
    request.setTimeoutSeconds(JOB_TIMEOUT_SECONDS);
    request.setParameters(Map.of("libraryId", libraryId.toString(), "itemIds", itemIds));
    JobEntity job = taskOrchestrationService.createTask(request);

    commandQueue.sendCommand(
        CommandMessage.builder()
            .queueType(ProviderQueueCommands.CONTENT_DATACENTER_CLEANUP)
            .entityType(com.yorel.muxon.api.model.EntityType.PROVIDER)
            .entityId(providerId)
            .payload(Map.of(ProviderQueueMetadataKeys.ITEM_IDS, itemIds))
            .metadata(
                Map.of(
                    "source",
                    "core-services",
                    ProviderQueueMetadataKeys.JOB_ID,
                    job.getId().toString(),
                    ProviderQueueMetadataKeys.LIBRARY_ID,
                    libraryId.toString()))
            .source("core-services")
            .actorType("SYSTEM")
            .actorService("core-services")
            .createdAt(Instant.now())
            .correlationId(job.getId().toString())
            .build());
    log.info(
        "Content copy cleanup queued: libraryId={}, itemCount={}, providerId={}, jobId={}",
        libraryId,
        itemIds.size(),
        providerId,
        job.getId());
  }

  private List<UUID> itemIds(UUID libraryId) {
    return contentItemRepository.findByLibraryId(libraryId).stream()
        .map(ContentItemEntity::getId)
        .toList();
  }

  private List<ContentLibraryDistributionEntity> replicated(UUID libraryId) {
    return distributionRepository.findByLibraryIdOrderByDatacenterId(libraryId).stream()
        .filter(distribution -> !NEVER_REPLICATED.equals(distribution.getReplicateStatus()))
        .toList();
  }

  private Set<UUID> providersHolding(List<ContentLibraryDistributionEntity> distributions) {
    return distributions.stream()
        .map(
            distribution ->
                datacenterRepository.findByIdWithNodeClusterAndProvider(
                    distribution.getDatacenterId()))
        .flatMap(Optional::stream)
        .map(datacenter -> datacenter.getNodeCluster().getProvider())
        .filter(provider -> ProviderType.PROXMOX.equals(provider.getType()))
        .map(ProviderEntity::getId)
        .collect(Collectors.toSet());
  }
}
