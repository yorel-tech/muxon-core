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

import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.NodeCluster;
import com.yorel.muxon.api.model.ProviderStatus;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.ProviderStorageEntity;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.ProviderStorageRepository;
import com.yorel.muxon.providers.ProviderConnectionInfo;
import com.yorel.muxon.providers.ProviderSdk;
import com.yorel.muxon.providers.ProviderSdkConnectionTestResult;
import com.yorel.muxon.providers.libvirt.LibvirtNodeInventorySupport;
import com.yorel.muxon.providers.libvirt.LibvirtProviderSdk;
import com.yorel.muxon.providers.proxmox.ProxmoxHardwareReader;
import com.yorel.muxon.providers.proxmox.ProxmoxNodeInventoryProvider;
import com.yorel.muxon.providers.proxmox.ProxmoxProviderSdk;
import com.yorel.muxon.providers.storage.StorageDiscoveryProvider;
import com.yorel.muxon.providers.storage.StorageDiscoveryProviderRegistry;
import com.yorel.muxon.providers.usage.NodeHardware;
import com.yorel.muxon.spi.queue.CommandInterruptedException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.spi.queue.ProviderQueueMetadataKeys;
import com.yorel.muxon.worker.JobEventPublisher;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes provider-scoped commands claimed from {@link CommandQueue}.
 *
 * <p>Polling is done by an external service (OSS orchestrator poller or enterprise worker-service).
 */
@Service
public class ProviderTaskExecutor {

  private static final Logger logger = LoggerFactory.getLogger(ProviderTaskExecutor.class);

  private static final String META_CORRELATION_ID = "connectionTestCorrelationId";
  private static final String META_MESSAGE = "connectionTestMessage";
  private static final String META_LATENCY_MS = "connectionTestLatencyMs";

  private static final String META_INVENTORY_CLUSTER_KIND = "muxon.inventory.kind";
  private static final String META_INVENTORY_NODE_SOURCE = "muxon.inventory.source";
  private static final String CLUSTER_KIND_PROXMOX = "proxmox";

  @Autowired private CommandQueue commandQueue;
  @Autowired private ProviderRepository providerRepository;
  @Autowired private ProviderStorageRepository providerStorageRepository;
  @Autowired private StorageDiscoveryProviderRegistry storageDiscoveryProviderRegistry;
  @Autowired private JobEventPublisher jobEvents;
  @Autowired private NodeRepository nodeRepository;
  @Autowired private VmMoveChecks moveChecks;
  @Autowired private NodeClusterRepository nodeClusterRepository;

  @Value("${muxon.provider.storage-discovery-execution-timeout-seconds:300}")
  private int defaultStorageDiscoveryExecutionTimeoutSeconds;

  @Value("${muxon.provider.inventory-sync-execution-timeout-seconds:900}")
  private int defaultInventorySyncExecutionTimeoutSeconds;

  @Transactional
  public void execute(CommandMessage entry) {
    String queueType = entry.queueType();
    logger.info(
        "Processing provider command: id={}, queueType={}, entityId={}, correlationId={}",
        entry.id(),
        queueType,
        entry.entityId(),
        entry.correlationId());

    if (Objects.equals(queueType, ProviderQueueCommands.CONNECTION_TEST)) {
      processConnectionTest(entry);
      return;
    }
    if (Objects.equals(queueType, ProviderQueueCommands.CAPABILITIES_DISCOVERY)) {
      processCapabilitiesDiscovery(entry);
      return;
    }
    if (Objects.equals(queueType, ProviderQueueCommands.STORAGE_DISCOVERY)) {
      processStorageDiscovery(entry);
      return;
    }
    if (Objects.equals(queueType, ProviderQueueCommands.INVENTORY_SYNC)) {
      processInventorySync(entry);
      return;
    }
    if (Objects.equals(queueType, ProviderQueueCommands.MOVE_CHECK)) {
      try {
        commandQueue.completeWithPayload(entry, moveChecks.answer(entry));
      } catch (RuntimeException e) {
        Interruptions.rethrow(e);
        commandQueue.markFailed(entry, e.getMessage());
      }
      return;
    }

    logger.warn(
        "Unknown provider queue type {}; marking completed. commandId={}", queueType, entry.id());
    commandQueue.markCompleted(entry);
  }

  private void processConnectionTest(CommandMessage entry) {
    UUID providerId = entry.entityId();
    ProviderEntity entity = providerRepository.findById(providerId).orElse(null);
    if (entity == null) {
      commandQueue.markFailed(entry, "Provider not found: " + providerId);
      return;
    }

    try {
      ProviderSdk sdk = resolveProviderSdk(entity.getType());
      ProviderConnectionInfo connectionInfo =
          ProviderConnectionInfo.builder()
              .endpoint(entity.getEndpoint())
              .credentials(entity.getConnectionCredentials())
              .connectionConfig(Map.of())
              .build();

      ProviderSdkConnectionTestResult testResult = sdk.testConnection(connectionInfo);

      String correlationId = entry.correlationId();
      if (entity.getMetadata() == null) {
        entity.setMetadata(new HashMap<>());
      }
      if (correlationId != null) {
        entity.getMetadata().put(META_CORRELATION_ID, correlationId);
      }
      entity.getMetadata().put(META_MESSAGE, testResult.message());
      entity.getMetadata().put(META_LATENCY_MS, String.valueOf(testResult.latencyMs()));

      if (testResult.capabilities() != null) {
        entity.setCapabilities(testResult.capabilities());
      }

      entity.setStatus(
          testResult.success() ? ProviderStatus.ACTIVE.name() : ProviderStatus.ERROR.name());
      entity.setUpdatedAt(Instant.now());
      providerRepository.save(entity);
      logger.info(
          "Provider connection test completed: providerId={}, success={}, status={}, message={}",
          providerId,
          testResult.success(),
          entity.getStatus(),
          testResult.message());

      if (testResult.success()) {
        commandQueue.markCompleted(entry);
      } else {
        commandQueue.markFailed(entry, testResult.message());
      }
    } catch (Exception e) {
      Interruptions.rethrow(e);
      logger.error(
          "Provider connection test failed unexpectedly for {}: {}", providerId, e.getMessage(), e);

      if (entity.getMetadata() == null) {
        entity.setMetadata(new HashMap<>());
      }
      entity.getMetadata().put(META_MESSAGE, "Connection failed: " + e.getMessage());
      entity.getMetadata().put(META_LATENCY_MS, String.valueOf(0));
      entity.setStatus(ProviderStatus.ERROR.name());
      entity.setUpdatedAt(Instant.now());
      providerRepository.save(entity);

      commandQueue.markFailed(entry, e.getMessage());
    }
  }

  private void processStorageDiscovery(CommandMessage entry) {
    UUID providerId = entry.entityId();
    UUID jobId = parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.JOB_ID));
    int execTimeoutSec =
        parseExecutionTimeoutSeconds(
            entry.metadata().get(ProviderQueueMetadataKeys.EXECUTION_TIMEOUT_SECONDS));

    logger.info(
        "Storage discovery command claimed: commandId={}, providerId={}, jobId={}, executionTimeoutSeconds={}",
        entry.id(),
        providerId,
        jobId,
        execTimeoutSec);

    ProviderEntity entity = providerRepository.findById(providerId).orElse(null);
    if (entity == null) {
      String msg = "Provider not found: " + providerId;
      jobEvents.failed(entry, jobId, msg);
      return;
    }

    String providerType = entity.getType().toString().toLowerCase(Locale.ROOT);
    if (storageDiscoveryProviderRegistry.getProvider(providerType).isEmpty()) {
      String msg = "No storage discovery provider for type: " + providerType;
      logger.warn("Storage discovery aborted: providerId={}, {}", providerId, msg);
      jobEvents.failed(entry, jobId, msg);
      return;
    }

    try (JobEventPublisher.KeepAlive heartbeat = jobEvents.keepAlive(entry, jobId)) {
      jobEvents.started(entry, jobId, "Discovering storage from provider");
      logger.info(
          "Storage discovery invoking provider adapter: providerId={}, providerType={}, jobId={}, timeoutSeconds={}",
          providerId,
          providerType,
          jobId,
          execTimeoutSec);

      int discoveredCount =
          runStorageDiscoveryAndPersist(providerId, providerType, entity, execTimeoutSec);

      providerStorageRepository.flush();
      jobEvents.completed(
          entry,
          jobId,
          String.format(
              Locale.US,
              "{\"discoveredCount\":%d,\"providerId\":\"%s\"}",
              discoveredCount,
              providerId));
      logger.info(
          "Storage discovery persisted and job completed: commandId={}, providerId={}, entries={}, jobId={}",
          entry.id(),
          providerId,
          discoveredCount,
          jobId);
    } catch (CommandInterruptedException e) {
      throw e;
    } catch (TimeoutException e) {
      String msg = "Storage discovery timed out after " + execTimeoutSec + "s";
      logger.error(
          "Storage discovery timed out: providerId={}, jobId={}, timeoutSeconds={}",
          providerId,
          jobId,
          execTimeoutSec,
          e);
      jobEvents.failed(entry, jobId, msg);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      String msg = cause.getMessage() != null ? cause.getMessage() : "Storage discovery failed";
      logger.error(
          "Storage discovery failed: providerId={}, jobId={}, error={}",
          providerId,
          jobId,
          msg,
          cause);
      jobEvents.failed(entry, jobId, msg);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      String msg = "Storage discovery interrupted";
      logger.error("Storage discovery interrupted: providerId={}, jobId={}", providerId, jobId, e);
      jobEvents.failed(entry, jobId, msg);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      String msg = e.getMessage() != null ? e.getMessage() : "Storage discovery failed";
      logger.error("Storage discovery failed: providerId={}, jobId={}", providerId, jobId, e);
      jobEvents.failed(entry, jobId, msg);
    }
  }

  private void processInventorySync(CommandMessage entry) {
    UUID providerId = entry.entityId();
    UUID jobId = parseUuid(entry.metadata().get(ProviderQueueMetadataKeys.JOB_ID));
    int execTimeoutSec =
        parseInventorySyncExecutionTimeoutSeconds(
            entry.metadata().get(ProviderQueueMetadataKeys.EXECUTION_TIMEOUT_SECONDS));

    logger.info(
        "Provider inventory sync claimed: commandId={}, providerId={}, jobId={}, executionTimeoutSeconds={}",
        entry.id(),
        providerId,
        jobId,
        execTimeoutSec);

    ProviderEntity entity = providerRepository.findById(providerId).orElse(null);
    if (entity == null) {
      String msg = "Provider not found: " + providerId;
      jobEvents.failed(entry, jobId, msg);
      return;
    }

    String providerType = entity.getType().toString().toLowerCase(Locale.ROOT);
    if (!"proxmox".equals(providerType) && !"libvirt".equals(providerType)) {
      String msg = "Provider inventory sync is not supported for type: " + providerType;
      jobEvents.failed(entry, jobId, msg);
      return;
    }

    if (storageDiscoveryProviderRegistry.getProvider(providerType).isEmpty()) {
      String msg = "No storage discovery provider for type: " + providerType;
      jobEvents.failed(entry, jobId, msg);
      return;
    }

    try (JobEventPublisher.KeepAlive heartbeat = jobEvents.keepAlive(entry, jobId)) {
      jobEvents.started(entry, jobId, "Syncing provider inventory");
      int nodeCount;
      if ("proxmox".equals(providerType)) {
        jobEvents.step(entry, jobId, "Refreshing provider capabilities");
        refreshCapabilitiesFromSdk(entity);
        jobEvents.step(entry, jobId, "Syncing Proxmox nodes and cluster");
        nodeCount = syncProxmoxNodesAndCluster(providerId, entity);
      } else {
        jobEvents.step(entry, jobId, "Refreshing Libvirt node metrics");
        nodeCount = refreshLibvirtNodes(providerId);
      }

      jobEvents.step(entry, jobId, "Discovering storage from provider");

      int storageCount =
          runStorageDiscoveryAndPersist(providerId, providerType, entity, execTimeoutSec);

      providerStorageRepository.flush();
      jobEvents.completed(
          entry,
          jobId,
          String.format(
              Locale.US,
              "{\"providerId\":\"%s\",\"nodeCount\":%d,\"discoveredStorageCount\":%d}",
              providerId,
              nodeCount,
              storageCount));
      logger.info(
          "Provider inventory sync completed: commandId={}, providerId={}, nodesTouched={}, storageEntries={}, jobId={}",
          entry.id(),
          providerId,
          nodeCount,
          storageCount,
          jobId);
    } catch (CommandInterruptedException e) {
      throw e;
    } catch (TimeoutException e) {
      String msg = "Provider inventory sync timed out after " + execTimeoutSec + "s";
      logger.error(
          "Provider inventory sync timed out: providerId={}, jobId={}", providerId, jobId, e);
      jobEvents.failed(entry, jobId, msg);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      String msg =
          cause.getMessage() != null ? cause.getMessage() : "Provider inventory sync failed";
      logger.error(
          "Provider inventory sync failed: providerId={}, jobId={}, error={}",
          providerId,
          jobId,
          msg,
          cause);
      jobEvents.failed(entry, jobId, msg);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      String msg = "Provider inventory sync interrupted";
      logger.error(
          "Provider inventory sync interrupted: providerId={}, jobId={}", providerId, jobId, e);
      jobEvents.failed(entry, jobId, msg);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      String msg = e.getMessage() != null ? e.getMessage() : "Provider inventory sync failed";
      logger.error("Provider inventory sync failed: providerId={}, jobId={}", providerId, jobId, e);
      jobEvents.failed(entry, jobId, msg);
    }
  }

  private int runStorageDiscoveryAndPersist(
      UUID providerId, String providerType, ProviderEntity entity, int execTimeoutSec)
      throws Exception {
    Optional<StorageDiscoveryProvider> discoveryProvider =
        storageDiscoveryProviderRegistry.getProvider(providerType);
    if (discoveryProvider.isEmpty()) {
      throw new IllegalStateException("No storage discovery provider for type: " + providerType);
    }
    Map<String, Object> connectionInfo = buildProviderConnectionMap(entity, providerType);
    List<StorageDiscoveryProvider.DiscoveredStorage> discoveredStorage =
        discoveryProvider
            .get()
            .discoverStorage(providerId, connectionInfo)
            .get(execTimeoutSec, TimeUnit.SECONDS);

    logger.info(
        "Storage discovery adapter returned {} entries: providerId={}",
        discoveredStorage.size(),
        providerId);

    persistDiscoveredStorage(providerId, providerType, discoveredStorage);
    return discoveredStorage.size();
  }

  private Map<String, Object> buildProviderConnectionMap(
      ProviderEntity entity, String providerType) {
    Map<String, Object> connectionInfo = new HashMap<>();
    connectionInfo.put("endpoint", entity.getEndpoint());
    connectionInfo.put("credentials", entity.getConnectionCredentials());
    if ("libvirt".equals(providerType)) {
      connectionInfo.put("uri", entity.getEndpoint());
    }
    return connectionInfo;
  }

  private void persistDiscoveredStorage(
      UUID providerId,
      String providerType,
      List<StorageDiscoveryProvider.DiscoveredStorage> discoveredStorage) {
    Instant syncTime = Instant.now();
    Set<String> discoveredExternalIds = new HashSet<>();
    for (StorageDiscoveryProvider.DiscoveredStorage discovered : discoveredStorage) {
      String externalId = discovered.externalId();
      if (externalId == null || externalId.isBlank()) {
        logger.warn(
            "Skipping discovered storage with blank external_id: providerId={}", providerId);
        continue;
      }
      discoveredExternalIds.add(externalId);
      ProviderStorageEntity storageEntity =
          providerStorageRepository
              .findByProviderIdAndExternalId(providerId, externalId)
              .orElseGet(
                  () -> {
                    ProviderStorageEntity e = new ProviderStorageEntity();
                    e.setProviderId(providerId);
                    return e;
                  });
      storageEntity.setProviderType(providerType);
      storageEntity.setExternalId(externalId);
      storageEntity.setName(discovered.name());
      storageEntity.setStorageType(discovered.storageType());
      storageEntity.setCapabilities(discovered.capabilities());
      storageEntity.setMetrics(discovered.metrics());
      storageEntity.setNodeId(discovered.nodeId());
      storageEntity.setEnabled(true);
      storageEntity.setSyncedAt(syncTime);
      providerStorageRepository.save(storageEntity);
    }

    List<ProviderStorageEntity> toRemove =
        providerStorageRepository.findByProviderId(providerId).stream()
            .filter(row -> !discoveredExternalIds.contains(row.getExternalId()))
            .toList();
    if (!toRemove.isEmpty()) {
      providerStorageRepository.deleteAll(toRemove);
    }
  }

  private void refreshCapabilitiesFromSdk(ProviderEntity entity) throws Exception {
    UUID providerId = entity.getId();
    ProviderSdk sdk = resolveProviderSdk(entity.getType());
    ProviderConnectionInfo connectionInfo =
        ProviderConnectionInfo.builder()
            .endpoint(entity.getEndpoint())
            .credentials(entity.getConnectionCredentials())
            .connectionConfig(Map.of())
            .build();

    Map<String, String> capabilities = sdk.getCapabilities(connectionInfo);
    if (capabilities != null) {
      entity.setCapabilities(capabilities);
    }
    if (entity.getMetadata() == null) {
      entity.setMetadata(new HashMap<>());
    }
    entity.getMetadata().put("capabilitiesLastDiscoveredAt", Instant.now().toString());
    entity.setUpdatedAt(Instant.now());
    providerRepository.save(entity);
    logger.info(
        "Provider capabilities refreshed during inventory sync: providerId={}, keys={}",
        providerId,
        capabilities != null ? capabilities.keySet() : Set.of());
  }

  private int syncProxmoxNodesAndCluster(UUID providerId, ProviderEntity entity) {
    Map<String, Object> connectionInfo = buildProviderConnectionMap(entity, "proxmox");
    ProxmoxNodeInventoryProvider inventory = new ProxmoxNodeInventoryProvider();
    ProxmoxNodeInventoryProvider.InventorySnapshot snapshot =
        inventory.discoverInventory(connectionInfo);
    List<ProxmoxNodeInventoryProvider.DiscoveredNode> discovered = snapshot.nodes();
    NodeClusterEntity cluster = resolveProxmoxInventoryCluster(entity, snapshot.clusterName());
    ProxmoxHardwareReader hardware =
        ProxmoxHardwareReader.connect(entity.getEndpoint(), entity.getConnectionCredentials());
    Set<String> seen = new HashSet<>();
    Instant now = Instant.now();

    for (ProxmoxNodeInventoryProvider.DiscoveredNode dn : discovered) {
      seen.add(dn.name());
      NodeEntity node =
          nodeRepository
              .findByProvider_IdAndExternalId(providerId, dn.name())
              .orElseGet(
                  () -> {
                    NodeEntity n = new NodeEntity();
                    n.setProvider(entity);
                    n.setExternalId(dn.name());
                    return n;
                  });
      node.setName(dn.name());
      node.setCluster(cluster);
      if (dn.maxCpu() > 0) {
        node.setCpuTotal(dn.maxCpu());
      }
      if (dn.maxMemBytes() > 0) {
        long memMb = dn.maxMemBytes() / (1024L * 1024L);
        if (memMb > 0 && memMb <= Integer.MAX_VALUE) {
          node.setMemMb((int) memMb);
        }
      }
      node.setStatus(mapProxmoxNodeStatus(dn.rawStatus()));
      if (node.getStatus() == Node.StatusEnum.READY) {
        // Keeps the last known count when the node does not answer.
        hardware
            .read(dn.name())
            .map(NodeHardware::cpuSockets)
            .filter(sockets -> sockets > 0)
            .ifPresent(node::setCpuSockets);
      }
      node.setLastSeenAt(now);
      if (node.getMetadata() == null) {
        node.setMetadata(new HashMap<>());
      }
      node.getMetadata().put(META_INVENTORY_NODE_SOURCE, CLUSTER_KIND_PROXMOX);
      nodeRepository.save(node);
    }

    removeStaleProxmoxInventoryNodes(providerId, cluster.getId(), seen);
    return discovered.size();
  }

  private NodeClusterEntity resolveProxmoxInventoryCluster(
      ProviderEntity entity, Optional<String> proxmoxClusterName) {
    UUID providerId = entity.getId();
    String external = proxmoxClusterName.map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
    String fallbackName = entity.getName() + " (Proxmox)";
    String displayName = external != null ? external : fallbackName;

    List<NodeClusterEntity> clusters = nodeClusterRepository.findByProvider_Id(providerId);
    for (NodeClusterEntity c : clusters) {
      if (CLUSTER_KIND_PROXMOX.equals(clusterInventoryKind(c))) {
        if (external == null) {
          return c;
        }
        boolean changed = false;
        if (!Objects.equals(external, c.getExternalId())) {
          c.setExternalId(external);
          changed = true;
        }
        if (!external.equals(c.getName())) {
          c.setName(external);
          changed = true;
        }
        if (changed) {
          logger.info(
              "Proxmox inventory cluster row updated from API: providerId={}, name={}, externalId={}",
              providerId,
              external,
              external);
          return nodeClusterRepository.save(c);
        }
        return c;
      }
    }
    NodeClusterEntity c = new NodeClusterEntity(displayName);
    c.setProvider(entity);
    c.setStatus(NodeCluster.StatusEnum.READY);
    if (external != null) {
      c.setExternalId(external);
    }
    c.getMetadata().put(META_INVENTORY_CLUSTER_KIND, CLUSTER_KIND_PROXMOX);
    NodeClusterEntity saved = nodeClusterRepository.save(c);
    if (external != null) {
      logger.info(
          "Created Proxmox inventory cluster from API name: providerId={}, name={}",
          providerId,
          external);
    }
    return saved;
  }

  private static String clusterInventoryKind(NodeClusterEntity c) {
    return c.getMetadata() != null ? c.getMetadata().get(META_INVENTORY_CLUSTER_KIND) : null;
  }

  private void removeStaleProxmoxInventoryNodes(
      UUID providerId, UUID inventoryClusterId, Set<String> seenExternalIds) {
    List<NodeEntity> all = nodeRepository.findByProviderId(providerId);
    List<NodeEntity> toDelete = new java.util.ArrayList<>();
    for (NodeEntity n : all) {
      if (n.getCluster() == null) {
        continue;
      }
      if (!inventoryClusterId.equals(n.getCluster().getId())) {
        continue;
      }
      if (!CLUSTER_KIND_PROXMOX.equals(inventoryNodeSource(n))) {
        continue;
      }
      if (n.getExternalId() != null && !seenExternalIds.contains(n.getExternalId())) {
        toDelete.add(n);
      }
    }
    if (!toDelete.isEmpty()) {
      nodeRepository.deleteAll(toDelete);
      logger.info(
          "Removed {} stale Proxmox inventory node(s) for provider {}",
          toDelete.size(),
          providerId);
    }
  }

  private static String inventoryNodeSource(NodeEntity n) {
    return n.getMetadata() != null ? n.getMetadata().get(META_INVENTORY_NODE_SOURCE) : null;
  }

  private static Node.StatusEnum mapProxmoxNodeStatus(String raw) {
    if (raw == null || raw.isBlank()) {
      return Node.StatusEnum.UNKNOWN;
    }
    return switch (raw.trim().toLowerCase(Locale.ROOT)) {
      case "online" -> Node.StatusEnum.READY;
      case "offline" -> Node.StatusEnum.DOWN;
      default -> Node.StatusEnum.UNKNOWN;
    };
  }

  private int refreshLibvirtNodes(UUID providerId) {
    List<NodeEntity> nodes = nodeRepository.findByProviderId(providerId);
    int ok = 0;
    for (NodeEntity node : nodes) {
      try {
        String uri = LibvirtNodeInventorySupport.connectionUriForNode(node);
        Map<String, String> creds =
            node.getCredentials() != null ? node.getCredentials() : Map.of();
        Optional<LibvirtNodeInventorySupport.Hardware> hw =
            LibvirtNodeInventorySupport.probe(uri, creds);
        if (hw.isPresent()) {
          if (hw.get().cpuTotal() > 0) {
            node.setCpuTotal(hw.get().cpuTotal());
          }
          if (hw.get().cpuSockets() > 0) {
            node.setCpuSockets(hw.get().cpuSockets());
          }
          if (hw.get().memMb() > 0) {
            node.setMemMb(hw.get().memMb());
          }
          node.setStatus(Node.StatusEnum.READY);
          node.setLastSeenAt(Instant.now());
          nodeRepository.save(node);
          ok++;
        } else {
          logger.warn(
              "Libvirt node refresh failed for node {} (no hardware from libvirt)", node.getId());
          node.setStatus(Node.StatusEnum.DOWN);
          nodeRepository.save(node);
        }
      } catch (Exception e) {
        Interruptions.rethrow(e);
        logger.warn("Libvirt node refresh failed for node {}: {}", node.getId(), e.getMessage());
        node.setStatus(Node.StatusEnum.DOWN);
        nodeRepository.save(node);
      }
    }
    return ok;
  }

  private int parseInventorySyncExecutionTimeoutSeconds(String raw) {
    if (raw == null || raw.isBlank()) {
      return defaultInventorySyncExecutionTimeoutSeconds;
    }
    try {
      int v = Integer.parseInt(raw.trim());
      return v > 0 ? v : defaultInventorySyncExecutionTimeoutSeconds;
    } catch (NumberFormatException e) {
      return defaultInventorySyncExecutionTimeoutSeconds;
    }
  }

  private int parseExecutionTimeoutSeconds(String raw) {
    if (raw == null || raw.isBlank()) {
      return defaultStorageDiscoveryExecutionTimeoutSeconds;
    }
    try {
      int v = Integer.parseInt(raw.trim());
      return v > 0 ? v : defaultStorageDiscoveryExecutionTimeoutSeconds;
    } catch (NumberFormatException e) {
      return defaultStorageDiscoveryExecutionTimeoutSeconds;
    }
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

  private void processCapabilitiesDiscovery(CommandMessage entry) {
    UUID providerId = entry.entityId();
    ProviderEntity entity = providerRepository.findById(providerId).orElse(null);
    if (entity == null) {
      commandQueue.markFailed(entry, "Provider not found: " + providerId);
      return;
    }

    try {
      ProviderSdk sdk = resolveProviderSdk(entity.getType());
      ProviderConnectionInfo connectionInfo =
          ProviderConnectionInfo.builder()
              .endpoint(entity.getEndpoint())
              .credentials(entity.getConnectionCredentials())
              .connectionConfig(Map.of())
              .build();

      Map<String, String> capabilities = sdk.getCapabilities(connectionInfo);
      if (capabilities != null) {
        entity.setCapabilities(capabilities);
      }
      if (entity.getMetadata() == null) {
        entity.setMetadata(new HashMap<>());
      }
      entity.getMetadata().put("capabilitiesLastDiscoveredAt", Instant.now().toString());
      entity.setUpdatedAt(Instant.now());
      providerRepository.save(entity);
      logger.info(
          "Provider capabilities discovery completed: providerId={}, capabilitiesKeys={}",
          providerId,
          capabilities != null ? capabilities.keySet() : Set.of());
      commandQueue.markCompleted(entry);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      logger.warn("Capabilities discovery failed for provider {}: {}", providerId, e.getMessage());
      commandQueue.markFailed(entry, e.getMessage());
    }
  }

  private ProviderSdk resolveProviderSdk(com.yorel.muxon.api.model.ProviderType type) {
    return switch (type) {
      case PROXMOX -> new ProxmoxProviderSdk();
      case LIBVIRT -> new LibvirtProviderSdk();
    };
  }
}
