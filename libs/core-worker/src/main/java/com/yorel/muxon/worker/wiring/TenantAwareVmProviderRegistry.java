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
package com.yorel.muxon.worker.wiring;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.ProviderStorageEntity;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.ProviderStorageRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.resolver.TransactionalGrantProviderResolver;
import com.yorel.muxon.providers.MockVmProvider;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.backup.BackupProvider;
import com.yorel.muxon.providers.libvirt.LibvirtVmProvider;
import com.yorel.muxon.providers.proxmox.ProxmoxBackups;
import com.yorel.muxon.providers.proxmox.ProxmoxNodeInventoryProvider;
import com.yorel.muxon.providers.proxmox.ProxmoxVmProvider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Registry for VM providers with tenant datacenter grant resolution and caching.
 *
 * <p>This is used by worker executors to resolve a provider and provider context for a VM's
 * tenant-datacenter grant.
 */
@Component
public class TenantAwareVmProviderRegistry {

  private static final Logger logger = LoggerFactory.getLogger(TenantAwareVmProviderRegistry.class);
  private static final long CACHE_TTL_MS = 300_000L;

  private final TransactionalGrantProviderResolver grantProviderResolver;
  private final ProviderRepository providerRepository;
  private final ProviderStorageRepository providerStorageRepository;
  private final NodeRepository nodeRepository;
  private final VmRepository vmRepository;
  private final NodePlacement nodePlacement;

  private static final class CachedEntry {
    final Optional<VmProvider> provider;
    final long expireAt;

    CachedEntry(Optional<VmProvider> provider, long expireAt) {
      this.provider = provider;
      this.expireAt = expireAt;
    }
  }

  private final Map<UUID, CachedEntry> cache = new ConcurrentHashMap<>();

  public TenantAwareVmProviderRegistry(
      TransactionalGrantProviderResolver grantProviderResolver,
      ProviderRepository providerRepository,
      ProviderStorageRepository providerStorageRepository,
      NodeRepository nodeRepository,
      VmRepository vmRepository,
      NodePlacement nodePlacement) {
    this.grantProviderResolver = grantProviderResolver;
    this.providerRepository = providerRepository;
    this.providerStorageRepository = providerStorageRepository;
    this.nodeRepository = nodeRepository;
    this.vmRepository = vmRepository;
    this.nodePlacement = nodePlacement;
  }

  /** The context for an existing VM, or for work that is about no VM in particular. */
  public Optional<com.yorel.muxon.providers.ProviderContext> createContextForTenantDatacenter(
      UUID tenantDatacenterGrantId) {
    return contextFor(tenantDatacenterGrantId, null);
  }

  /**
   * The context for creating a VM, targeting the node that {@link NodePlacement} picks.
   *
   * @throws com.yorel.muxon.db.placement.NoNodeFitsException if no node may take the VM
   */
  public Optional<com.yorel.muxon.providers.ProviderContext> createContextForNewVm(
      UUID tenantDatacenterGrantId, UUID vmId) {
    return contextFor(tenantDatacenterGrantId, vmId);
  }

  private NodeEntity placeNewVm(
      UUID newVm, UUID tenantDatacenterGrantId, List<NodeEntity> providerNodes) {
    // A datacenter covers one node cluster, which need not be every node of the provider.
    List<NodeEntity> clusterNodes = nodeRepository.findByGrantId(tenantDatacenterGrantId);
    return nodePlacement.choose(
        tenantDatacenterGrantId, newVm, clusterNodes.isEmpty() ? providerNodes : clusterNodes);
  }

  private Optional<com.yorel.muxon.providers.ProviderContext> contextFor(
      UUID tenantDatacenterGrantId, UUID newVm) {
    Optional<String> providerIdOpt =
        grantProviderResolver.resolveProviderId(tenantDatacenterGrantId);
    if (providerIdOpt.isEmpty()) {
      logger.debug(
          "createContext: no provider id for tenantDatacenterGrantId={}", tenantDatacenterGrantId);
      return Optional.empty();
    }
    Optional<com.yorel.muxon.providers.ProviderContext> ctx =
        createContextForProvider(
            UUID.fromString(providerIdOpt.get()), tenantDatacenterGrantId, newVm);
    if (ctx.isEmpty()) {
      logger.debug(
          "createContext: failed for tenantDatacenterGrantId={}, providerId={}",
          tenantDatacenterGrantId,
          providerIdOpt.get());
    } else if (logger.isDebugEnabled()) {
      logger.debug(
          "createContext: grantId={}, providerId={}, type={}, metadata={}",
          tenantDatacenterGrantId,
          providerIdOpt.get(),
          ctx.get().getProviderType(),
          ctx.get().getMetadata());
    }
    return ctx;
  }

  private Optional<com.yorel.muxon.providers.ProviderContext> createContextForProvider(
      UUID providerId, UUID tenantDatacenterGrantId, UUID newVm) {
    Optional<ProviderEntity> providerEntityOpt = providerRepository.findById(providerId);
    if (providerEntityOpt.isEmpty()) {
      return Optional.empty();
    }
    ProviderEntity providerEntity = providerEntityOpt.get();
    ProviderType type = providerEntity.getType();
    return switch (type) {
      case LIBVIRT -> createLibvirtContext(providerEntity, tenantDatacenterGrantId, newVm);
      case PROXMOX -> createProxmoxContext(providerEntity, tenantDatacenterGrantId, newVm);
      default -> Optional.empty();
    };
  }

  private Optional<com.yorel.muxon.providers.ProviderContext> createLibvirtContext(
      ProviderEntity providerEntity, UUID tenantDatacenterGrantId, UUID newVm) {
    List<NodeEntity> nodes = nodeRepository.findByProviderId(providerEntity.getId());
    if (nodes.isEmpty()) {
      return Optional.empty();
    }
    NodeEntity target =
        newVm == null ? anyNode(nodes) : placeNewVm(newVm, tenantDatacenterGrantId, nodes);
    return Optional.of(
        new com.yorel.muxon.providers.libvirt.LibvirtProviderContext(
            providerEntity, nodeRepository, target.getId()));
  }

  private Optional<com.yorel.muxon.providers.ProviderContext> createProxmoxContext(
      ProviderEntity providerEntity, UUID tenantDatacenterGrantId, UUID newVm) {
    ProxmoxNodeInfo nodeInfo =
        selectTargetNodeForProxmox(providerEntity, tenantDatacenterGrantId, newVm);
    if (nodeInfo == null) {
      logger.warn(
          "No Proxmox node available for provider {} and tenant grant {}",
          providerEntity.getId(),
          tenantDatacenterGrantId);
      return Optional.empty();
    }
    String preferredStorage = getPreferredStorage(tenantDatacenterGrantId);
    String importSource =
        resolveProxmoxImportSourceStorage(providerEntity.getId(), preferredStorage).orElse(null);
    if (importSource != null) {
      logger.debug(
          "Proxmox VM disk pool {} vs content import pool {} for provider {}",
          preferredStorage,
          importSource,
          providerEntity.getId());
    }
    return Optional.of(
        new com.yorel.muxon.providers.proxmox.ProxmoxProviderContext(
            providerEntity,
            nodeInfo.nodeName(),
            nodeInfo.nodeId(),
            preferredStorage,
            importSource));
  }

  private static NodeEntity anyNode(List<NodeEntity> nodes) {
    return nodes.stream().filter(NodeEntity::isActive).findFirst().orElse(nodes.getFirst());
  }

  private ProxmoxNodeInfo selectTargetNodeForProxmox(
      ProviderEntity providerEntity, UUID tenantDatacenterGrantId, UUID newVm) {
    List<NodeEntity> nodes = nodeRepository.findByProviderId(providerEntity.getId());
    if (!nodes.isEmpty()) {
      NodeEntity selected =
          newVm == null ? anyNode(nodes) : placeNewVm(newVm, tenantDatacenterGrantId, nodes);
      String nodeName = selected.getName();
      String nodeExternalId = selected.getExternalId();
      String proxmoxNodeId =
          nodeExternalId != null && !nodeExternalId.isBlank() ? nodeExternalId : nodeName;
      if (proxmoxNodeId == null || proxmoxNodeId.isBlank()) {
        logger.warn(
            "Selected Proxmox node row {} has no usable name/externalId for tenant grant {}",
            selected.getId(),
            tenantDatacenterGrantId);
        return null;
      }
      if (nodeName == null || nodeName.isBlank()) {
        nodeName = proxmoxNodeId;
      }
      return new ProxmoxNodeInfo(nodeName, proxmoxNodeId);
    }
    try {
      Map<String, Object> connectionInfo = new HashMap<>();
      connectionInfo.put("endpoint", providerEntity.getEndpoint());
      connectionInfo.put("credentials", providerEntity.getConnectionCredentials());
      ProxmoxNodeInventoryProvider inventoryProvider = new ProxmoxNodeInventoryProvider();
      List<ProxmoxNodeInventoryProvider.DiscoveredNode> discovered =
          inventoryProvider.discoverNodes(connectionInfo);
      if (discovered.isEmpty()) {
        logger.warn(
            "No Proxmox nodes discovered live for provider {} and tenant grant {}",
            providerEntity.getId(),
            tenantDatacenterGrantId);
        return null;
      }
      ProxmoxNodeInventoryProvider.DiscoveredNode selected = discovered.getFirst();
      String proxmoxNode = selected.name();
      if (proxmoxNode == null || proxmoxNode.isBlank()) {
        logger.warn(
            "Discovered Proxmox node has blank name for provider {} and tenant grant {}",
            providerEntity.getId(),
            tenantDatacenterGrantId);
        return null;
      }
      return new ProxmoxNodeInfo(proxmoxNode, proxmoxNode);
    } catch (Exception e) {
      logger.warn(
          "Failed to discover Proxmox nodes live for provider {} and tenant grant {}: {}",
          providerEntity.getId(),
          tenantDatacenterGrantId,
          e.getMessage());
      return null;
    }
  }

  private String getPreferredStorage(UUID tenantDatacenterGrantId) {
    return PlacementStore.PROXMOX_DISKS;
  }

  /**
   * When new VM disks use LVM/thin pools but content-library images were uploaded to
   * directory-backed storage (e.g. {@code local:import/...}), return that storage's Proxmox id for
   * {@code import-from}.
   */
  private Optional<String> resolveProxmoxImportSourceStorage(
      UUID providerId, String diskStoragePool) {
    if (diskStoragePool == null || diskStoragePool.isBlank()) {
      return Optional.empty();
    }
    String diskLower = diskStoragePool.toLowerCase(Locale.ROOT);
    if (!diskLower.contains("lvm")) {
      return Optional.empty();
    }
    List<ProviderStorageEntity> storages =
        providerStorageRepository.findByProviderIdAndEnabled(providerId, true);
    List<ProviderStorageEntity> candidates = new ArrayList<>();
    for (ProviderStorageEntity ps : storages) {
      if (!"proxmox".equalsIgnoreCase(ps.getProviderType())) {
        continue;
      }
      if (diskStoragePool.equals(ps.getExternalId())) {
        continue;
      }
      if (!pathStyleProxmoxImportStorage(ps)) {
        continue;
      }
      if (!storageAcceptsImportContent(ps)) {
        continue;
      }
      candidates.add(ps);
    }
    if (candidates.isEmpty()) {
      return Optional.empty();
    }
    candidates.sort(
        Comparator.comparing(ProviderStorageEntity::getExternalId, String.CASE_INSENSITIVE_ORDER));
    Optional<ProviderStorageEntity> localNamed =
        candidates.stream().filter(s -> "local".equalsIgnoreCase(s.getExternalId())).findFirst();
    return Optional.of(localNamed.orElse(candidates.getFirst()).getExternalId());
  }

  private static boolean pathStyleProxmoxImportStorage(ProviderStorageEntity ps) {
    String t = ps.getStorageType();
    if (t == null) {
      return false;
    }
    return switch (t.toLowerCase(Locale.ROOT)) {
      case "dir", "nfs", "cifs" -> true;
      default -> false;
    };
  }

  private static boolean storageAcceptsImportContent(ProviderStorageEntity ps) {
    if (ps.getCapabilities() == null) {
      return false;
    }
    Object raw = ps.getCapabilities().get("content_types");
    if (raw == null) {
      return false;
    }
    List<String> types = new ArrayList<>();
    if (raw instanceof List<?> list) {
      for (Object o : list) {
        if (o != null) {
          types.add(o.toString().trim().toLowerCase(Locale.ROOT));
        }
      }
    } else {
      for (String part : raw.toString().split(",")) {
        String t = part.trim().toLowerCase(Locale.ROOT);
        if (!t.isEmpty()) {
          types.add(t);
        }
      }
    }
    return types.contains("import");
  }

  private record ProxmoxNodeInfo(String nodeName, String nodeId) {}

  public Optional<VmProvider> resolveProviderForTenantDatacenter(UUID tenantDatacenterGrantId) {
    Optional<String> providerIdOpt =
        grantProviderResolver.resolveProviderId(tenantDatacenterGrantId);
    if (providerIdOpt.isEmpty()) {
      logger.warn("No provider found for tenant datacenter grant {}", tenantDatacenterGrantId);
      return Optional.empty();
    }
    return getProviderById(providerIdOpt.get());
  }

  public Optional<VmProvider> getProviderById(String providerId) {
    try {
      UUID providerUuid = UUID.fromString(providerId);
      CachedEntry cached = cache.get(providerUuid);
      if (cached != null && cached.expireAt > System.currentTimeMillis()) {
        logger.debug("Cache hit for provider ID {}", providerId);
        return cached.provider;
      }
      Optional<VmProvider> provider = resolveProviderFromDatabase(providerUuid);
      cache.put(providerUuid, new CachedEntry(provider, System.currentTimeMillis() + CACHE_TTL_MS));
      return provider;
    } catch (IllegalArgumentException e) {
      // not a UUID
    }
    if ("mock".equalsIgnoreCase(providerId)) {
      return Optional.of(new MockVmProvider());
    }
    logger.warn(
        "Cannot resolve VmProvider for id '{}': not a known UUID or logical provider id",
        providerId);
    return Optional.empty();
  }

  private Optional<VmProvider> resolveProviderFromDatabase(UUID providerUuid) {
    Optional<ProviderEntity> providerEntityOpt = providerRepository.findById(providerUuid);
    if (providerEntityOpt.isEmpty()) {
      logger.warn("No ProviderEntity found for ID {}", providerUuid);
      return Optional.empty();
    }
    ProviderEntity providerEntity = providerEntityOpt.get();
    ProviderType type = providerEntity.getType();
    return switch (type) {
      case LIBVIRT -> Optional.of(new LibvirtVmProvider(providerUuid, nodeRepository));
      case PROXMOX ->
          Optional.of(
              new ProxmoxVmProvider(
                  providerUuid, providerRepository, vmRepository, nodeRepository));
      default -> Optional.empty();
    };
  }

  /** Backups of the provider's VMs. Empty when it does not exist or does not support them. */
  public Optional<BackupProvider> backupsOf(UUID providerId) {
    return providerRepository
        .findById(providerId)
        .filter(provider -> provider.getType() == ProviderType.PROXMOX)
        .map(
            provider ->
                ProxmoxBackups.connect(
                    provider.getEndpoint(), provider.getConnectionCredentials()));
  }

  public Map<String, VmProvider> getAllProviders() {
    Map<String, VmProvider> allProviders = new ConcurrentHashMap<>();
    allProviders.put("mock", new MockVmProvider());
    List<ProviderEntity> providerEntities = providerRepository.findAll();
    for (ProviderEntity providerEntity : providerEntities) {
      Optional<VmProvider> provider = resolveProviderFromDatabase(providerEntity.getId());
      provider.ifPresent(vmProvider -> allProviders.put(vmProvider.id(), vmProvider));
    }
    return allProviders;
  }

  public void clearCache() {
    cache.clear();
    logger.info("Cleared provider cache");
  }
}
