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

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.ContentItemDistributionEntity;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.ProviderStorageEntity;
import com.yorel.muxon.db.repository.ContentItemDistributionRepository;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.ProviderStorageRepository;
import com.yorel.muxon.providers.proxmox.ProxmoxLibraryCopies;
import com.yorel.muxon.providers.proxmox.ProxmoxStorageUploader;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.spi.queue.ProviderQueueMetadataKeys;
import com.yorel.muxon.worker.JobEventPublisher;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Executes content-library scoped commands claimed from {@link CommandQueue}.
 *
 * <p>Polling is done by an external service (OSS orchestrator poller or enterprise worker-service).
 */
@Service
public class ContentTaskExecutor {

  private static final Logger logger = LoggerFactory.getLogger(ContentTaskExecutor.class);

  @Autowired private CommandQueue commandQueue;
  @Autowired private ProviderRepository providerRepository;
  @Autowired private ProviderStorageRepository providerStorageRepository;
  @Autowired private ProxmoxStorageUploader proxmoxStorageUploader;
  @Autowired private ContentItemRepository contentItemRepository;
  @Autowired private ContentItemDistributionRepository contentItemDistributionRepository;
  @Autowired private EntityEventQueue entityEventQueue;
  @Autowired private JobRepository jobRepository;
  @Autowired private NodeRepository nodeRepository;
  @Autowired private JobEventPublisher jobEvents;

  /**
   * Not transactional: an upload can take hours, and its progress must be visible while it runs.
   */
  public void execute(CommandMessage entry) {
    String queueType = entry.queueType();
    if (ProviderQueueCommands.CONTENT_DATACENTER_REPLICATE.equals(queueType)) {
      processContentDatacenterReplicate(entry);
      return;
    }
    if (ProviderQueueCommands.CONTENT_DATACENTER_CLEANUP.equals(queueType)) {
      processContentDatacenterCleanup(entry);
      return;
    }

    // This executor only knows content-library related queue types.
    logger.warn(
        "Unknown content queue type {}; marking completed. commandId={}", queueType, entry.id());
    commandQueue.markCompleted(entry.id());
  }

  private void processContentDatacenterReplicate(CommandMessage entry) {
    UUID providerId = entry.entityId();
    UUID jobId = parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.JOB_ID));
    UUID libraryId = parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.LIBRARY_ID));
    UUID datacenterId = parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.DATACENTER_ID));
    UUID distributionId =
        parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.DISTRIBUTION_ID));
    String artifactRootStr = entry.metadata().get(ProviderQueueMetadataKeys.ARTIFACT_ROOT);
    String storagePoolIdsRaw = entry.metadata().get(ProviderQueueMetadataKeys.STORAGE_POOL_IDS);
    int execTimeoutSec =
        parseIntOrDefault(
            entry.metadata().get(ProviderQueueMetadataKeys.EXECUTION_TIMEOUT_SECONDS), 300);

    logger.info(
        "Content datacenter replicate claimed: commandId={}, providerId={}, jobId={}, libraryId={}, datacenterId={}, distributionId={}",
        entry.id(),
        providerId,
        jobId,
        libraryId,
        datacenterId,
        distributionId);
    if (logger.isDebugEnabled()) {
      logger.debug(
          "Content datacenter replicate config: commandId={}, artifactRoot={}, storagePoolIds={}, executionTimeoutSec={}",
          entry.id(),
          artifactRootStr,
          storagePoolIdsRaw,
          execTimeoutSec);
    }

    if (jobId == null
        || libraryId == null
        || datacenterId == null
        || distributionId == null
        || artifactRootStr == null
        || artifactRootStr.isBlank()
        || storagePoolIdsRaw == null
        || storagePoolIdsRaw.isBlank()) {
      String msg =
          "Content datacenter replicate missing required metadata (jobId, libraryId, datacenterId, distributionId, artifactRoot, storagePoolIds)";
      jobEvents.failed(entry.id(), jobId, msg);
      commandQueue.markFailed(entry.id(), msg);
      return;
    }

    ProviderEntity entity = providerRepository.findById(providerId).orElse(null);
    if (entity == null) {
      String msg = "Provider not found: " + providerId;
      jobEvents.failed(entry.id(), jobId, msg);
      publishDistributionFailed(distributionId, entry.id(), msg, 0);
      commandQueue.markFailed(entry.id(), msg);
      return;
    }
    if (!ProviderType.PROXMOX.equals(entity.getType())) {
      String msg =
          "Content datacenter replicate is only supported for Proxmox providers (got "
              + entity.getType()
              + ")";
      jobEvents.failed(entry.id(), jobId, msg);
      publishDistributionFailed(distributionId, entry.id(), msg, 0);
      commandQueue.markFailed(entry.id(), msg);
      return;
    }

    if (isCancelled(jobId)) {
      cancelReplicate(entry.id(), jobId, distributionId);
      return;
    }

    try (JobEventPublisher.KeepAlive heartbeat = jobEvents.keepAlive(entry.id(), jobId)) {
      jobEvents.started(entry.id(), jobId, "Uploading content library to Proxmox storage");
      Path artifactRoot = Path.of(artifactRootStr).toAbsolutePath().normalize();
      ProxmoxStorageUploader.PveAuthSession session =
          proxmoxStorageUploader.authenticate(entity.getEndpoint(), entity.getCredentials());

      List<ContentItemEntity> items = contentItemRepository.findByLibraryId(libraryId);
      List<ContentItemEntity> available =
          items.stream().filter(i -> "available".equalsIgnoreCase(i.getContentStatus())).toList();
      Map<UUID, String> distributionItemStatus =
          contentItemDistributionRepository
              .findByDistributionIdOrderByContentItemId(distributionId)
              .stream()
              .collect(
                  Collectors.toUnmodifiableMap(
                      ContentItemDistributionEntity::getContentItemId,
                      ContentItemDistributionEntity::getStatus,
                      (a, b) -> b));
      if (logger.isDebugEnabled()) {
        logger.debug(
            "Content datacenter replicate upload phase: providerId={}, providerType={}, endpoint={}, libraryItemCount={}, availableItemCount={}, distributionRowCount={}",
            providerId,
            entity.getType(),
            entity.getEndpoint(),
            items.size(),
            available.size(),
            distributionItemStatus.size());
      }

      List<ProviderStorageEntity> poolEntities = new ArrayList<>();
      for (String poolIdRaw : storagePoolIdsRaw.split(",")) {
        String storagePoolId = poolIdRaw.trim();
        if (storagePoolId.isEmpty()) {
          continue;
        }
        ProviderStorageEntity ps =
            providerStorageRepository
                .findByProviderIdAndExternalId(providerId, storagePoolId)
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "Provider storage not found for provider "
                                + providerId
                                + " storage "
                                + storagePoolId));
        String nodeName = ps.getNodeId();
        if (nodeName == null || nodeName.isBlank()) {
          throw new IllegalStateException(
              "Provider storage " + storagePoolId + " has no node id (run inventory sync)");
        }
        poolEntities.add(ps);
      }
      if (poolEntities.isEmpty()) {
        throw new IllegalStateException("No valid storage pools in metadata");
      }

      int uploadCount = 0;
      if (available.isEmpty()) {
        jobEvents.completed(entry.id(), jobId, replicateResult(libraryId, datacenterId, 0));
        publishDistributionCompleted(distributionId, entry.id());
        commandQueue.markCompleted(entry.id());
        return;
      }
      Map<UUID, List<String>> nodesByPool = new HashMap<>();
      for (ProviderStorageEntity ps : poolEntities) {
        nodesByPool.put(ps.getId(), nodesHolding(providerId, ps));
      }
      long copies = nodesByPool.values().stream().mapToLong(List::size).sum();
      long totalBytes = 0;
      for (ContentItemEntity item : available) {
        totalBytes += copies * uploadSize(artifactRoot, item);
      }
      UploadProgress progress =
          new UploadProgress(
              totalBytes,
              percent -> {
                jobEvents.progress(entry.id(), jobId, percent);
                publishDistributionProgress(distributionId, entry.id(), percent);
              });
      for (ContentItemEntity item : available) {
        String rel = item.getProviderRelativePath();
        if (rel == null || rel.isBlank()) {
          throw new IllegalStateException(
              "Content item " + item.getId() + " has no provider relative path");
        }
        Path src = artifactRoot.resolve(rel).normalize();
        if (!src.startsWith(artifactRoot)) {
          throw new IllegalStateException("Refusing to read outside artifact root: " + src);
        }
        if (!Files.isRegularFile(src)) {
          throw new IllegalStateException(
              "Missing artifact file for item " + item.getId() + " at " + src);
        }
        String leaf = src.getFileName().toString();
        long sizeBytes = Files.size(src);

        String rowStatus = distributionItemStatus.get(item.getId());
        if (rowStatus != null && "READY".equalsIgnoreCase(rowStatus)) {
          if (logger.isDebugEnabled()) {
            logger.debug(
                "Skipping Proxmox upload (already READY for this distribution): contentItemId={}, path={}",
                item.getId(),
                src);
          }
          progress.fileDone(copies * uploadSize(artifactRoot, item));
          continue;
        }

        List<Path> uploads = filesToUpload(item.getContentType(), src);
        for (ProviderStorageEntity ps : poolEntities) {
          String storagePoolId = ps.getExternalId().trim();
          for (String nodeName : nodesByPool.get(ps.getId())) {
            for (Path file : uploads) {
              if (isCancelled(jobId)) {
                cancelReplicate(entry.id(), jobId, distributionId);
                return;
              }
              String fileName = file.getFileName().toString();
              String proxmoxContent =
                  ProxmoxStorageUploader.resolveProxmoxContentTypeForItem(
                      item.getContentType(), fileName);
              ensureStorageAcceptsProxmoxContent(ps, proxmoxContent);
              String uploadName =
                  ProxmoxStorageUploader.encodeMuxonUploadFilename(
                      libraryId, item.getId(), fileName);
              String upid =
                  proxmoxStorageUploader.upload(
                      entity.getEndpoint(),
                      session,
                      nodeName,
                      storagePoolId,
                      proxmoxContent,
                      uploadName,
                      file,
                      item.getContentType(),
                      progress::sending);
              proxmoxStorageUploader.waitForTask(
                  entity.getEndpoint(), session, nodeName, upid, execTimeoutSec);
              progress.fileDone(Files.size(file));
              uploadCount++;
            }
          }
        }

        publishDistributionItemUpdated(
            distributionId,
            entry.id(),
            item.getId(),
            "READY",
            sizeBytes,
            true,
            null,
            progress.percent());
      }

      jobEvents.completed(entry.id(), jobId, replicateResult(libraryId, datacenterId, uploadCount));
      publishDistributionCompleted(distributionId, entry.id());
      logger.info(
          "Content datacenter replicate completed: commandId={}, jobId={}, uploadCount={}",
          entry.id(),
          jobId,
          uploadCount);
      commandQueue.markCompleted(entry.id());
    } catch (Exception e) {
      String msg = e.getMessage() != null ? e.getMessage() : "Content datacenter replicate failed";
      logger.error(
          "Content datacenter replicate failed: providerId={}, jobId={}", providerId, jobId, e);
      jobEvents.failed(entry.id(), jobId, msg);
      publishDistributionFailed(distributionId, entry.id(), msg, 0);
      commandQueue.markFailed(entry.id(), msg);
    }
  }

  /** Deletes the copies of items that no longer exist, so everything needed is in the command. */
  private void processContentDatacenterCleanup(CommandMessage entry) {
    UUID jobId = parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.JOB_ID));
    if (isCancelled(jobId)) {
      jobEvents.cancelled(entry.id(), jobId);
      commandQueue.markFailed(entry.id(), "Cleanup was cancelled");
      return;
    }
    try (JobEventPublisher.KeepAlive heartbeat = jobEvents.keepAlive(entry.id(), jobId)) {
      jobEvents.started(entry.id(), jobId, "Deleting library copies from Proxmox storage");
      UUID libraryId = UUID.fromString(entry.metadata().get(ProviderQueueMetadataKeys.LIBRARY_ID));
      List<UUID> itemIds =
          ((List<?>) entry.payload().get(ProviderQueueMetadataKeys.ITEM_IDS))
              .stream().map(id -> UUID.fromString(id.toString())).toList();
      ProviderEntity provider =
          providerRepository
              .findById(entry.entityId())
              .orElseThrow(
                  () -> new IllegalStateException("Provider not found: " + entry.entityId()));

      ProxmoxLibraryCopies.Result result =
          copiesOn(provider.getEndpoint(), provider.getCredentials()).delete(libraryId, itemIds);
      logger.info(
          "Content copy cleanup: jobId={}, libraryId={}, deleted={}, skippedStorages={}, problems={}",
          jobId,
          libraryId,
          result.deleted(),
          result.skippedStorages(),
          result.problems());
      if (!result.problems().isEmpty()) {
        throw new IllegalStateException(
            "Some copies may be left on Proxmox: " + String.join("; ", result.problems()));
      }
      jobEvents.completed(entry.id(), jobId, cleanupResult(libraryId, result));
      commandQueue.markCompleted(entry.id());
    } catch (Exception e) {
      String msg = e.getMessage() != null ? e.getMessage() : "Content copy cleanup failed";
      logger.error("Content copy cleanup failed: jobId={}", jobId, e);
      jobEvents.failed(entry.id(), jobId, msg);
      commandQueue.markFailed(entry.id(), msg);
    }
  }

  ProxmoxLibraryCopies copiesOn(String endpoint, Map<String, String> credentials) {
    return ProxmoxLibraryCopies.connect(endpoint, credentials);
  }

  private static String cleanupResult(UUID libraryId, ProxmoxLibraryCopies.Result result) {
    String skipped =
        result.skippedStorages().stream()
            .map(storage -> "\"" + storage + "\"")
            .collect(Collectors.joining(","));
    return String.format(
        Locale.US,
        "{\"libraryId\":\"%s\",\"deletedCount\":%d,\"skippedStorages\":[%s]}",
        libraryId,
        result.deleted(),
        skipped);
  }

  private void publishDistributionItemUpdated(
      UUID distributionId,
      UUID taskId,
      UUID contentItemId,
      String status,
      long sizeBytes,
      boolean checksumVerified,
      String errorMessage,
      int progressPercent) {
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("contentItemId", contentItemId.toString());
      payload.put("status", status);
      payload.put("sizeBytes", sizeBytes);
      payload.put("checksumVerified", checksumVerified);
      if (errorMessage != null) {
        payload.put("errorMessage", errorMessage);
      }
      payload.put("progressPercent", progressPercent);
      entityEventQueue.publishEntityEvent(
          EntityType.CONTENT_LIBRARY,
          distributionId,
          EntityEventQueue.EntityEventTypes.CL_DISTRIBUTION_ITEM_UPDATED,
          taskId,
          payload);
    } catch (Exception ex) {
      logger.warn("Failed to publish CL_DISTRIBUTION_ITEM_UPDATED: {}", ex.getMessage());
    }
  }

  private void publishDistributionProgress(UUID distributionId, UUID taskId, int percent) {
    entityEventQueue.publishEntityEvent(
        EntityType.CONTENT_LIBRARY,
        distributionId,
        EntityEventQueue.EntityEventTypes.CL_DISTRIBUTION_PROGRESS,
        taskId,
        Map.of("progressPercent", percent));
  }

  private void publishDistributionCompleted(UUID distributionId, UUID taskId) {
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("progressPercent", 100);
      payload.put("lastReplicatedAt", Instant.now().toString());
      entityEventQueue.publishEntityEvent(
          EntityType.CONTENT_LIBRARY,
          distributionId,
          EntityEventQueue.EntityEventTypes.CL_DISTRIBUTION_COMPLETED,
          taskId,
          payload);
    } catch (Exception ex) {
      logger.warn("Failed to publish CL_DISTRIBUTION_COMPLETED: {}", ex.getMessage());
    }
  }

  private void publishDistributionFailed(
      UUID distributionId, UUID taskId, String errorMessage, Integer progressPercent) {
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("errorMessage", errorMessage != null ? errorMessage : "unknown");
      if (progressPercent != null) {
        payload.put("progressPercent", progressPercent);
      }
      entityEventQueue.publishEntityEvent(
          EntityType.CONTENT_LIBRARY,
          distributionId,
          EntityEventQueue.EntityEventTypes.CL_DISTRIBUTION_FAILED,
          taskId,
          payload);
    } catch (Exception ex) {
      logger.warn("Failed to publish CL_DISTRIBUTION_FAILED: {}", ex.getMessage());
    }
  }

  private static void ensureStorageAcceptsProxmoxContent(
      ProviderStorageEntity ps, String proxmoxContent) {
    if (ps.getCapabilities() == null) {
      return;
    }
    Object raw = ps.getCapabilities().get("content_types");
    if (raw == null) {
      return;
    }
    List<String> types = new ArrayList<>();
    if (raw instanceof List<?> list) {
      for (Object o : list) {
        if (o != null) {
          types.add(o.toString().trim());
        }
      }
    } else {
      for (String part : raw.toString().split(",")) {
        String t = part.trim();
        if (!t.isEmpty()) {
          types.add(t);
        }
      }
    }
    if (types.isEmpty()) {
      return;
    }
    String want = proxmoxContent.trim().toLowerCase(Locale.ROOT);
    boolean ok = types.stream().anyMatch(t -> t.toLowerCase(Locale.ROOT).equals(want));
    if (!ok) {
      throw new IllegalArgumentException(
          "Proxmox storage \""
              + ps.getExternalId()
              + "\" does not accept content type "
              + proxmoxContent
              + "; allowed: "
              + types);
    }
  }

  /**
   * A VM template is a directory: its catalog file is {@code template.json}, which Proxmox cannot
   * import, and the disks to upload are in {@code disks/} beside it.
   */
  static List<Path> filesToUpload(String catalogContentType, Path artifact) throws IOException {
    if (!"vm_template".equalsIgnoreCase(catalogContentType)
        || !"template.json".equalsIgnoreCase(artifact.getFileName().toString())) {
      return List.of(artifact);
    }
    Path disks = artifact.resolveSibling("disks");
    if (!Files.isDirectory(disks)) {
      throw new IOException("VM template has no disks directory: " + disks);
    }
    try (Stream<Path> files = Files.list(disks)) {
      List<Path> found =
          files.filter(f -> f.getFileName().toString().endsWith(".qcow2")).sorted().toList();
      if (found.isEmpty()) {
        throw new IOException("VM template has no disk images in " + disks);
      }
      return found;
    }
  }

  /** Bytes sent for one copy of an item. An item that cannot be read fails when its turn comes. */
  private static long uploadSize(Path artifactRoot, ContentItemEntity item) {
    String rel = item.getProviderRelativePath();
    if (rel == null || rel.isBlank()) {
      return 0;
    }
    Path src = artifactRoot.resolve(rel).normalize();
    if (!src.startsWith(artifactRoot)) {
      return 0;
    }
    try {
      long size = 0;
      for (Path file : filesToUpload(item.getContentType(), src)) {
        size += Files.size(file);
      }
      return size;
    } catch (IOException e) {
      return 0;
    }
  }

  /**
   * Nodes that need their own copy. Storage that is not shared (such as {@code local}) is a
   * separate directory on every node, and a VM can only import from the node it is created on.
   */
  private List<String> nodesHolding(UUID providerId, ProviderStorageEntity pool) {
    boolean shared =
        pool.getCapabilities() != null && Boolean.TRUE.equals(pool.getCapabilities().get("shared"));
    if (!shared) {
      List<String> nodes =
          nodeRepository.findByProviderId(providerId).stream()
              .map(NodeEntity::getExternalId)
              .filter(name -> name != null && !name.isBlank())
              .sorted()
              .toList();
      if (!nodes.isEmpty()) {
        return nodes;
      }
    }
    return List.of(pool.getNodeId());
  }

  /** Reads the job row, which a worker may do; only the orchestrator writes it. */
  private boolean isCancelled(UUID jobId) {
    return jobRepository
        .findById(jobId)
        .map(
            job ->
                job.getStatus() == JobStatus.CANCELLED
                    || Boolean.TRUE.equals(job.getCancellationRequested()))
        .orElse(false);
  }

  private void cancelReplicate(UUID commandId, UUID jobId, UUID distributionId) {
    String msg = "Replication was cancelled";
    logger.info("Content datacenter replicate cancelled: commandId={}, jobId={}", commandId, jobId);
    jobEvents.cancelled(commandId, jobId);
    publishDistributionFailed(distributionId, commandId, msg, null);
    commandQueue.markFailed(commandId, msg);
  }

  private static String replicateResult(UUID libraryId, UUID datacenterId, int uploadCount) {
    return String.format(
        Locale.US,
        "{\"libraryId\":\"%s\",\"datacenterId\":\"%s\",\"uploadCount\":%d}",
        libraryId,
        datacenterId,
        uploadCount);
  }

  private static UUID parseUuid(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(raw.trim());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static int parseIntOrDefault(String raw, int def) {
    if (raw == null || raw.isBlank()) {
      return def;
    }
    try {
      int v = Integer.parseInt(raw.trim());
      return v > 0 ? v : def;
    } catch (NumberFormatException e) {
      return def;
    }
  }
}
