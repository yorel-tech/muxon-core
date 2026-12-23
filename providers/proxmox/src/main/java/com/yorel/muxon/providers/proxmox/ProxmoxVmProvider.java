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
package com.yorel.muxon.providers.proxmox;

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.GuestAgentInfo;
import com.yorel.muxon.providers.IsoAttachment;
import com.yorel.muxon.providers.ProviderCapabilities;
import com.yorel.muxon.providers.ProviderError;
import com.yorel.muxon.providers.Reference;
import com.yorel.muxon.providers.ResourceLimits;
import com.yorel.muxon.providers.ValidationResult;
import com.yorel.muxon.providers.VmComputeSize;
import com.yorel.muxon.providers.VmConsoleConnectionInfo;
import com.yorel.muxon.providers.VmConsoleRequest;
import com.yorel.muxon.providers.VmConsoleType;
import com.yorel.muxon.providers.VmCreationRequest;
import com.yorel.muxon.providers.VmCreationResult;
import com.yorel.muxon.providers.VmDeletionRequest;
import com.yorel.muxon.providers.VmDeletionResult;
import com.yorel.muxon.providers.VmDiskSize;
import com.yorel.muxon.providers.VmInfo;
import com.yorel.muxon.providers.VmIsoAttachProviderRequest;
import com.yorel.muxon.providers.VmIsoDetachProviderRequest;
import com.yorel.muxon.providers.VmListRequest;
import com.yorel.muxon.providers.VmOperationRequest;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.VmTemplateExportRequest;
import com.yorel.muxon.providers.VmTemplateExportResult;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import fr.freshperf.pve4j.Proxmox;
import fr.freshperf.pve4j.entities.nodes.PveNodesIndex;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuConfigUpdateOptions;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuCreateOptions;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuIndex;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuStatus;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuVmVncProxy;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Proxmox VM Provider implementation. Manages VM operations on Proxmox clusters using the PVE4J
 * library.
 *
 * <p>This provider is database-independent and uses external IDs directly for efficient API
 * operations without name resolution.
 */
public class ProxmoxVmProvider implements VmProvider {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxVmProvider.class);

  private final UUID providerId;
  private final ProviderRepository providerRepository;
  private final VmRepository vmRepository;
  private final NodeRepository nodeRepository;
  private final Map<ClientKey, Proxmox> clientCache = new ConcurrentHashMap<>();

  /**
   * Creates a new Proxmox VM provider instance.
   *
   * @param providerId The provider ID
   * @param providerRepository The provider repository for database access
   */
  public ProxmoxVmProvider(
      UUID providerId,
      ProviderRepository providerRepository,
      VmRepository vmRepository,
      NodeRepository nodeRepository) {
    this.providerId = providerId;
    this.providerRepository = providerRepository;
    this.vmRepository = vmRepository;
    this.nodeRepository = nodeRepository;
  }

  @Override
  public String id() {
    return "proxmox-" + providerId;
  }

  @Override
  public String description() {
    Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
    if (providerOpt.isEmpty()) {
      return "Muxon Proxmox provider (configuration not found)";
    }

    ProviderEntity provider = providerOpt.get();
    return "Muxon Proxmox provider for cluster: " + provider.getEndpoint();
  }

  @Override
  public CompletableFuture<VmCreationResult> createVm(VmCreationRequest request) {
    logger.info("Creating VM {} on Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            ProxmoxProviderContext context = (ProxmoxProviderContext) request.providerContext();
            Proxmox client = getOrCreateClient(context);

            // Get next available VMID from Proxmox
            int nextVmId = client.getCluster().getNextId().execute();
            String vmIdStr = String.valueOf(nextVmId);

            PveQemuCreateOptions createOptions = buildQemuCreateOptions(request, context);

            // Create VM on the target node
            String nodeName = resolveTargetNodeName(client, context);

            logger.info(
                "Creating VM {} with VMID {} on node {}", request.vmId(), nextVmId, nodeName);

            // Create VM and wait for completion
            client
                .getNodes()
                .get(nodeName)
                .getQemu()
                .create(nextVmId, createOptions)
                .waitForCompletion(client)
                .execute();

            if (hasSourceImage(request)) {
              long diskMb = VmDiskSize.firstDiskMb(request.spec(), 0);
              if (diskMb > 0) {
                ProxmoxDiskResizer.connect(context.getClusterEndpoint(), context.getCredentials())
                    .growTo(nodeName, nextVmId, "scsi0", diskMb);
              }
            }

            boolean autoStart = true;

            VmInfo vmInfo = null;
            if (autoStart) {
              logger.info("Starting VM {} on node {}", nextVmId, nodeName);
              client
                  .getNodes()
                  .get(nodeName)
                  .getQemu()
                  .get(nextVmId)
                  .start()
                  .waitForCompletion(client)
                  .execute();
              vmInfo = getVmInfoFromProxmox(client, nodeName, vmIdStr);
            } else {
              vmInfo =
                  VmInfo.builder()
                      .externalVmId(vmIdStr)
                      .status(VmStatus.STOPPED)
                      .powerState(VmPowerState.OFF)
                      .ipAddresses(List.of())
                      .hostname(null)
                      .resourceUsage(null)
                      .metadata(
                          Map.of(
                              "provider", "proxmox",
                              "node", nodeName,
                              "vmid", vmIdStr))
                      .lastUpdated(Instant.now())
                      .build();
            }

            logger.info("Successfully created VM {} with external ID: {}", request.vmId(), vmIdStr);

            return VmCreationResult.success(vmIdStr, vmInfo);

          } catch (Exception e) {
            logger.error(
                "Failed to create VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmCreationResult.failure(
                ProviderError.builder()
                    .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                    .message("Failed to create VM: " + e.getMessage())
                    .providerErrorCode("PROXMOX_ERROR")
                    .retryable(isRetryableError(e))
                    .details(
                        Map.of(
                            "provider", "proxmox",
                            "error", e.getClass().getSimpleName(),
                            "message", e.getMessage()))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmDeletionResult> deleteVm(VmDeletionRequest request) {
    logger.info("Deleting VM {} from Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Optional<VmEntity> vmEntityOpt = vmRepository.findById(request.vmId());
            if (vmEntityOpt.isEmpty()) {
              return VmDeletionResult.failure("VM not found");
            }
            String vmId = vmEntityOpt.get().getExternalId();
            if (vmId == null || vmId.isBlank()) {
              return VmDeletionResult.failure("VM has no external ID (Proxmox VMID)");
            }

            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) {
              return VmDeletionResult.failure("Provider not found");
            }

            ProxmoxProviderContext context =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(context);

            String nodeName = findVmNode(client, vmId);

            if (nodeName == null) {
              logger.warn("VM {} not found on any node", vmId);
              return VmDeletionResult.failure("VM not found");
            }

            // Stop VM if running
            try {
              client
                  .getNodes()
                  .get(nodeName)
                  .getQemu()
                  .get(Integer.parseInt(vmId))
                  .getStatus()
                  .execute();
              // VM exists, stop it first
              client
                  .getNodes()
                  .get(nodeName)
                  .getQemu()
                  .get(Integer.parseInt(vmId))
                  .stop()
                  .waitForCompletion(client)
                  .execute();
            } catch (Exception e) {
              // VM might already be stopped
              logger.debug("VM {} might already be stopped: {}", vmId, e.getMessage());
            }

            // Delete VM
            client
                .getNodes()
                .get(nodeName)
                .getQemu()
                .get(Integer.parseInt(vmId))
                .delete()
                .waitForCompletion(client)
                .execute();

            logger.info(
                "Successfully deleted VM {} from Proxmox provider {}", request.vmId(), providerId);

            return VmDeletionResult.success();

          } catch (Exception e) {
            logger.error(
                "Failed to delete VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmDeletionResult.failure(
                ProviderError.builder()
                    .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                    .message("Failed to delete VM: " + e.getMessage())
                    .providerErrorCode("PROXMOX_ERROR")
                    .retryable(isRetryableError(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> startVm(VmOperationRequest request) {
    logger.info("Starting VM {} on Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            // Implementation similar to deleteVm but for start operation
            // TODO: Implement start operation
            return VmOperationResult.failure("Start operation not yet implemented");
          } catch (Exception e) {
            logger.error(
                "Failed to start VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);
            return VmOperationResult.failure("Failed to start VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> stopVm(VmOperationRequest request) {
    logger.info("Stopping VM {} on Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            // TODO: Implement stop operation
            return VmOperationResult.failure("Stop operation not yet implemented");
          } catch (Exception e) {
            logger.error(
                "Failed to stop VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);
            return VmOperationResult.failure("Failed to stop VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> restartVm(VmOperationRequest request) {
    logger.info("Restarting VM {} on Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            // TODO: Implement restart operation
            return VmOperationResult.failure("Restart operation not yet implemented");
          } catch (Exception e) {
            logger.error(
                "Failed to restart VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);
            return VmOperationResult.failure("Failed to restart VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> suspendVm(VmOperationRequest request) {
    logger.info("Suspending VM {} on Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            // TODO: Implement suspend operation
            return VmOperationResult.failure("Suspend operation not yet implemented");
          } catch (Exception e) {
            logger.error(
                "Failed to suspend VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);
            return VmOperationResult.failure("Failed to suspend VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> resumeVm(VmOperationRequest request) {
    logger.info("Resuming VM {} on Proxmox provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            // TODO: Implement resume operation
            return VmOperationResult.failure("Resume operation not yet implemented");
          } catch (Exception e) {
            logger.error(
                "Failed to resume VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);
            return VmOperationResult.failure("Failed to resume VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<Optional<VmInfo>> getVmInfo(String externalVmId) {
    logger.debug("Getting VM info for {} on Proxmox provider {}", externalVmId, providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) {
              return Optional.empty();
            }

            ProxmoxProviderContext context =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(context);

            // Find VM across all nodes
            String nodeName = findVmNode(client, externalVmId);
            if (nodeName == null) {
              return Optional.empty();
            }

            VmInfo vmInfo = getVmInfoFromProxmox(client, nodeName, externalVmId);
            return Optional.of(vmInfo);

          } catch (Exception e) {
            logger.error(
                "Failed to get VM info for {} on Proxmox provider {}: {}",
                externalVmId,
                providerId,
                e.getMessage(),
                e);
            return Optional.empty();
          }
        });
  }

  @Override
  public CompletableFuture<List<VmInfo>> listVms(VmListRequest request) {
    logger.debug("Listing VMs on Proxmox provider {}", providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          List<VmInfo> vmList = new ArrayList<>();

          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) {
              return vmList;
            }

            ProxmoxProviderContext context =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(context);

            List<PveNodesIndex> nodes = client.getNodes().getIndex().execute();

            for (PveNodesIndex node : nodes) {
              try {
                List<PveQemuIndex> vms =
                    client.getNodes().get(node.getNode()).getQemu().getIndex().execute();

                for (PveQemuIndex vm : vms) {
                  VmInfo vmInfo =
                      getVmInfoFromProxmox(client, node.getNode(), String.valueOf(vm.getVmid()));
                  vmList.add(vmInfo);
                }
              } catch (Exception e) {
                logger.warn("Failed to list VMs on node {}: {}", node.getNode(), e.getMessage());
              }
            }

            logger.info("Found {} VMs on Proxmox provider {}", vmList.size(), providerId);
            return vmList;

          } catch (Exception e) {
            logger.error(
                "Failed to list VMs on Proxmox provider {}: {}", providerId, e.getMessage(), e);
            return vmList;
          }
        });
  }

  @Override
  public CompletableFuture<ProviderCapabilities> getCapabilities() {
    logger.debug("Getting capabilities for Proxmox provider {}", providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) {
              return getDefaultCapabilities();
            }

            ProxmoxProviderContext context =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(context);

            // Get cluster resources and capabilities
            // TODO: Implement proper capability discovery
            return ProviderCapabilities.builder()
                .supportedCpuTypes(List.of("kvm64", "host"))
                .supportedStorageClasses(List.of("local", "local-lvm", "nfs", "ceph"))
                .supportedNetworkTypes(List.of("bridge", "ovs"))
                .supportedOsTypes(List.of("linux", "windows", "bsd"))
                .resourceLimits(
                    ResourceLimits.builder()
                        .maxCpuCores(128)
                        .maxMemoryMb(1048576) // 1TB
                        .maxStorageGb(10240) // 10TB
                        .maxVms(1000)
                        .build())
                .features(
                    Map.of(
                        "cluster", true,
                        "liveMigration", true,
                        "ha", true,
                        "snapshots", true,
                        "templates", true))
                .build();

          } catch (Exception e) {
            logger.error(
                "Failed to get capabilities for Proxmox provider {}: {}",
                providerId,
                e.getMessage(),
                e);
            return getDefaultCapabilities();
          }
        });
  }

  @Override
  public CompletableFuture<ValidationResult> validateVmSpec(String spec) {
    logger.debug("Validating VM spec for Proxmox provider {}", providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          List<String> errors = new ArrayList<>();

          // Basic JSON validation
          if (spec == null || spec.trim().isEmpty()) {
            errors.add("VM spec cannot be null or empty");
          } else {
            try {
              if (!spec.trim().startsWith("{") || !spec.trim().endsWith("}")) {
                errors.add("VM spec must be a valid JSON object");
              }
            } catch (Exception e) {
              errors.add("VM spec is not valid JSON: " + e.getMessage());
            }
          }

          // Proxmox-specific validation would go here
          // TODO: Add validation for Proxmox-specific fields

          boolean valid = errors.isEmpty();
          if (valid) {
            logger.debug("VM spec validation passed for Proxmox provider {}", providerId);
          } else {
            logger.debug(
                "VM spec validation failed for Proxmox provider {}: {}", providerId, errors);
          }

          return ValidationResult.builder().valid(valid).errors(errors).build();
        });
  }

  // Helper methods

  private Proxmox getOrCreateClient(ProxmoxProviderContext context) {
    // Keyed by credentials too, so new passwords or TLS settings apply at once.
    ClientKey cacheKey = new ClientKey(context.getClusterEndpoint(), context.getCredentials());
    return clientCache.computeIfAbsent(
        cacheKey,
        key -> {
          try {
            return ProxmoxClients.connect(key.endpoint(), key.credentials());
          } catch (IOException e) {
            logger.error("Failed to create Proxmox client: {}", e.getMessage(), e);
            throw new IllegalStateException("Failed to connect to Proxmox: " + e.getMessage(), e);
          }
        });
  }

  private record ClientKey(String endpoint, Map<String, String> credentials) {
    ClientKey {
      credentials = credentials == null ? Map.of() : new HashMap<>(credentials);
    }

    @Override
    public String toString() {
      return endpoint;
    }
  }

  private String extractHost(String endpoint) {
    // Extract host from URL like "https://pve.example.com:8006"
    if (endpoint.startsWith("http://")) {
      return endpoint.substring(7).split(":")[0];
    } else if (endpoint.startsWith("https://")) {
      return endpoint.substring(8).split(":")[0];
    }
    return endpoint.split(":")[0];
  }

  PveQemuCreateOptions buildQemuCreateOptions(
      VmCreationRequest request, ProxmoxProviderContext context) {
    Map<String, Object> md = context.getMetadata();
    Object storage = md != null ? md.get("storagePool") : null;
    String diskStoragePool = storage != null ? storage.toString() : "local-lvm";
    Object importSrc = md != null ? md.get("importSourceStorage") : null;
    String importSourcePool =
        importSrc != null && !importSrc.toString().isBlank()
            ? importSrc.toString().trim()
            : diskStoragePool;
    String diskConfig = buildDiskConfig(diskStoragePool, importSourcePool, request);
    VmComputeSize size = VmComputeSize.fromSpec(request.spec());
    var builder =
        PveQemuCreateOptions.builder()
            .name("vm-" + request.vmId().toString().substring(0, 8))
            .memory(size.memoryMb())
            .cores(size.cpus())
            .ostype("l26")
            .onboot(true)
            .boot("order=scsi0;net0")
            // The default LSI controller has no driver in current cloud images.
            .scsihw("virtio-scsi-pci")
            .scsi(0, diskConfig);
    List<ResolvedNicAttachment> nics = request.nicAttachments();
    if (nics == null || nics.isEmpty()) {
      if (request.subnetId() != null) {
        throw new IllegalArgumentException(
            "subnet-backed VM " + request.vmId() + " has no resolved NIC; refusing vmbr0 fallback");
      }
      if (!ProxmoxNicRenderer.legacyEnabled(context.getMetadata())) {
        throw new IllegalArgumentException("legacy vmbr0 NIC is disabled for VM " + request.vmId());
      }
      logger.warn(
          "Deprecated legacy NIC for VM {}: attaching vmbr0 because the request has no subnet",
          request.vmId());
      builder = builder.net(0, ProxmoxNicRenderer.LEGACY_DEVICE);
    } else {
      List<String> devices = ProxmoxNicRenderer.renderAll(nics);
      for (int i = 0; i < devices.size(); i++) {
        builder = builder.net(i, devices.get(i));
      }
    }
    if (size.nestedVirtualization()) {
      // Only the host CPU type passes on the virtualization extensions a nested hypervisor needs.
      builder = builder.cpu("host");
    }
    // Enable QEMU guest agent when requested (always needed with customization)
    if (request.enableGuestAgent() || request.customizationSeed() != null) {
      builder = builder.agent(true);
    }

    // Customization seed ISO on ide2 (ide2 reserved for seed; user ISOs start at ide3)
    if (request.customizationSeed() != null) {
      String seedPath = request.customizationSeed().isoPath();
      builder = builder.ide(2, "file=" + seedPath + ",media=cdrom");
    }

    // User ISOs — attach starting at ide3
    List<IsoAttachment> isos = request.isoAttachments();
    if (isos != null && !isos.isEmpty()) {
      for (int i = 0; i < isos.size(); i++) {
        IsoAttachment iso = isos.get(i);
        String p = iso.isoPath() != null ? iso.isoPath() : "";
        builder =
            builder.ide(3 + i, p.isEmpty() ? "none,media=cdrom" : "file=" + p + ",media=cdrom");
      }
    }
    return builder.build();
  }

  /** Size of a new empty disk when the VM's spec does not give one. */
  private static final long DEFAULT_EMPTY_DISK_MB = 32 * 1024L;

  private static boolean hasSourceImage(VmCreationRequest request) {
    return request.sourceImagePath() != null && !request.sourceImagePath().isBlank();
  }

  private String buildDiskConfig(
      String diskStoragePool, String importSourceStorage, VmCreationRequest request) {
    String normalizedDisk = diskStoragePool != null ? diskStoragePool.toLowerCase(Locale.ROOT) : "";
    String importFromPath = request.sourceImagePath();
    // With import-from, 0 means "as large as the source image"; createVm grows the disk afterwards.
    // The size is in GiB and may have decimals.
    String sizeGib =
        hasSourceImage(request)
            ? "0"
            : BigDecimal.valueOf(VmDiskSize.firstDiskMb(request.spec(), DEFAULT_EMPTY_DISK_MB))
                .divide(BigDecimal.valueOf(1024))
                .toPlainString();
    String format = normalizedDisk.contains("lvm") ? "raw" : "qcow2";
    String base = diskStoragePool + ":" + sizeGib + ",format=" + format;
    if (hasSourceImage(request)) {
      String importVolId =
          resolveProxmoxImportFromVolumeId(importSourceStorage, importFromPath.trim());
      return base + ",import-from=" + importVolId;
    }
    return base;
  }

  /**
   * Proxmox {@code import-from} must be a volume ID {@code storage:volid}, not a filesystem path.
   * Replicated library images are uploaded to directory {@code import/} content; until
   * per-datacenter resolution exists, that pool is hardcoded to {@value
   * #HARDCODED_PROXMOX_DIR_IMPORT_STORAGE}. Non-library paths use {@code importSourceStorage} from
   * context metadata (default: disk pool).
   */
  static String resolveProxmoxImportFromVolumeId(String importSourceStorage, String pathOrVolid) {
    if (looksLikeProxmoxVolumeId(pathOrVolid)) {
      return pathOrVolid;
    }
    String fromLibrary = toReplicatedImportVolumeId(pathOrVolid);
    if (fromLibrary != null) {
      return fromLibrary;
    }
    return importSourceStorage + ":" + pathOrVolid;
  }

  private static final Pattern PVE_STORAGE_PREFIX = Pattern.compile("^[A-Za-z0-9_.-]+:.+");

  private static boolean looksLikeProxmoxVolumeId(String s) {
    return s != null && PVE_STORAGE_PREFIX.matcher(s).matches();
  }

  private static final String CONTENT_LIBRARIES = "/content-libraries/";

  /**
   * Proxmox directory storage id where {@link ProxmoxStorageUploader} places {@code import}
   * uploads. TODO: resolve per datacenter / content replication target (registry metadata was
   * unreliable without sync).
   */
  private static final String HARDCODED_PROXMOX_DIR_IMPORT_STORAGE = "local";

  private static String toReplicatedImportVolumeId(String providerRelativePath) {
    int m = providerRelativePath.indexOf(CONTENT_LIBRARIES);
    if (m < 0) {
      return null;
    }
    String tail = providerRelativePath.substring(m + CONTENT_LIBRARIES.length());
    String[] parts = tail.split("/", 3);
    if (parts.length < 3 || parts[2].isBlank()) {
      return null;
    }
    try {
      UUID libraryId = UUID.fromString(parts[0]);
      UUID itemId = UUID.fromString(parts[1]);
      // A template's disk is in disks/ under the item, but is uploaded under its file name.
      String leaf = parts[2].substring(parts[2].lastIndexOf('/') + 1);
      String uploadName = ProxmoxStorageUploader.encodeMuxonUploadFilename(libraryId, itemId, leaf);
      return HARDCODED_PROXMOX_DIR_IMPORT_STORAGE + ":import/" + uploadName;
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  private String resolveTargetNodeName(Proxmox client, ProxmoxProviderContext context) {
    Optional<Reference> targetResource = context.getTargetResource();
    if (targetResource.isPresent()) {
      Reference ref = targetResource.get();
      // For Proxmox, API operations should use externalId (node identifier) when available.
      if (ref.externalId() != null && !ref.externalId().isBlank()) {
        return ref.externalId();
      }
      if (ref.name() != null && !ref.name().isBlank()) {
        return ref.name();
      }
    }

    try {
      List<PveNodesIndex> nodes = client.getNodes().getIndex().execute();
      if (nodes != null && !nodes.isEmpty()) {
        String discoveredNode = nodes.get(0).getNode();
        if (discoveredNode != null && !discoveredNode.isBlank()) {
          logger.warn(
              "No target node in provider context; using discovered Proxmox node {}",
              discoveredNode);
          return discoveredNode;
        }
      }
    } catch (Exception e) {
      logger.warn("Failed to discover fallback Proxmox node: {}", e.getMessage());
    }

    throw new IllegalStateException(
        "No target Proxmox node available. Run provider inventory sync and ensure at least one node is discovered.");
  }

  private String findVmNode(Proxmox client, String vmId) {
    try {
      List<PveNodesIndex> nodes = client.getNodes().getIndex().execute();
      int vmIdInt = Integer.parseInt(vmId);

      for (PveNodesIndex node : nodes) {
        try {
          client.getNodes().get(node.getNode()).getQemu().get(vmIdInt).getStatus().execute();
          return node.getNode();
        } catch (Exception e) {
          // VM not on this node, continue
        }
      }
    } catch (Exception e) {
      logger.debug("Error searching for VM {}: {}", vmId, e.getMessage());
    }
    return null;
  }

  private VmInfo getVmInfoFromProxmox(Proxmox client, String nodeName, String vmId) {
    try {
      int vmIdInt = Integer.parseInt(vmId);
      PveQemuStatus status =
          client.getNodes().get(nodeName).getQemu().get(vmIdInt).getStatus().execute();

      VmStatus vmStatus = mapProxmoxStatus(status.getStatus());
      VmPowerState powerState = mapProxmoxPowerState(status.getStatus());

      List<String> ipAddresses = List.of();

      return VmInfo.builder()
          .externalVmId(vmId)
          .status(vmStatus)
          .powerState(powerState)
          .ipAddresses(ipAddresses)
          .hostname(status.getName())
          .resourceUsage(null)
          .metadata(
              Map.of(
                  "provider",
                  "proxmox",
                  "node",
                  nodeName,
                  "vmid",
                  vmId,
                  "status",
                  status.getStatus() != null ? status.getStatus() : "",
                  "uptime",
                  String.valueOf(status.getUptime())))
          .lastUpdated(Instant.now())
          .build();

    } catch (Exception e) {
      logger.error(
          "Failed to get VM info for {} on node {}: {}", vmId, nodeName, e.getMessage(), e);
      return VmInfo.builder()
          .externalVmId(vmId)
          .status(VmStatus.ERROR)
          .powerState(VmPowerState.UNKNOWN)
          .ipAddresses(List.of())
          .hostname(null)
          .resourceUsage(null)
          .metadata(Map.of("error", e.getMessage() != null ? e.getMessage() : "unknown"))
          .lastUpdated(Instant.now())
          .build();
    }
  }

  private VmStatus mapProxmoxStatus(String proxmoxStatus) {
    if (proxmoxStatus == null || proxmoxStatus.isBlank()) {
      return VmStatus.ERROR;
    }
    return switch (proxmoxStatus.toLowerCase()) {
      case "running" -> VmStatus.ACTIVE;
      case "stopped" -> VmStatus.STOPPED;
      case "paused" -> VmStatus.SUSPENDED;
      default -> VmStatus.ERROR;
    };
  }

  private VmPowerState mapProxmoxPowerState(String proxmoxStatus) {
    if (proxmoxStatus == null || proxmoxStatus.isBlank()) {
      return VmPowerState.UNKNOWN;
    }
    return switch (proxmoxStatus.toLowerCase()) {
      case "running" -> VmPowerState.ON;
      case "stopped" -> VmPowerState.OFF;
      case "paused" -> VmPowerState.SUSPENDED;
      default -> VmPowerState.UNKNOWN;
    };
  }

  private boolean isRetryableError(Exception e) {
    if (e.getMessage() == null) {
      return false;
    }
    String message = e.getMessage().toLowerCase();
    return message.contains("timeout")
        || message.contains("connection")
        || message.contains("network")
        || message.contains("temporary");
  }

  private ProviderCapabilities getDefaultCapabilities() {
    return ProviderCapabilities.builder()
        .supportedCpuTypes(List.of())
        .supportedStorageClasses(List.of())
        .supportedNetworkTypes(List.of())
        .supportedOsTypes(List.of())
        .resourceLimits(ResourceLimits.builder().build())
        .features(Map.of())
        .build();
  }

  @Override
  public CompletableFuture<VmOperationResult> attachIso(VmIsoAttachProviderRequest request) {
    logger.warn("attachIso not implemented for Proxmox provider");
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("ISO attach is not implemented for Proxmox"));
  }

  @Override
  public CompletableFuture<VmOperationResult> detachIso(VmIsoDetachProviderRequest request) {
    logger.warn("detachIso not implemented for Proxmox provider");
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("ISO detach is not implemented for Proxmox"));
  }

  @Override
  public CompletableFuture<VmTemplateExportResult> cloneVmAsTemplate(
      VmTemplateExportRequest request) {
    logger.warn("cloneVmAsTemplate not implemented for Proxmox provider");
    return CompletableFuture.completedFuture(
        VmTemplateExportResult.failure(
            ProviderError.builder()
                .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                .message("Template export is not implemented for Proxmox")
                .providerErrorCode("PROXMOX_EXPORT_NOT_IMPLEMENTED")
                .retryable(false)
                .build()));
  }

  @Override
  public CompletableFuture<VmConsoleConnectionInfo> getConsoleConnection(VmConsoleRequest request) {
    return CompletableFuture.supplyAsync(
        () -> {
          if (request.externalId() == null || request.externalId().isBlank()) {
            throw new IllegalStateException(
                "VM has no external id; console is unavailable until the VM is provisioned");
          }
          ProviderEntity provider =
              providerRepository
                  .findById(providerId)
                  .orElseThrow(() -> new IllegalStateException("Provider configuration not found"));
          ProxmoxProviderContext ctx =
              new ProxmoxProviderContext(provider, "node", "node", "local-lvm");
          Proxmox client = getOrCreateClient(ctx);
          String nodeName = findVmNode(client, request.externalId());
          if (nodeName == null) {
            throw new IllegalStateException("Could not locate VM on Proxmox cluster");
          }
          int vmid = Integer.parseInt(request.externalId().trim());
          try {
            PveQemuVmVncProxy proxy =
                client
                    .getNodes()
                    .get(nodeName)
                    .getQemu()
                    .get(vmid)
                    .getVnc()
                    .getVncProxy()
                    .execute();
            if (proxy == null) {
              throw new IllegalStateException("Proxmox returned empty VNC proxy response");
            }
            String password =
                proxy.getTicket() != null && !proxy.getTicket().isBlank()
                    ? proxy.getTicket()
                    : proxy.getPassword();
            if (password == null || password.isBlank()) {
              throw new IllegalStateException("Proxmox VNC proxy returned no vncticket");
            }
            int vncPort = proxy.getPort();
            String endpoint = provider.getEndpoint();
            String apiHost = resolveConsoleHost(provider, nodeName);
            String wsUrl =
                ProxmoxStorageUploader.buildQemuVncWebSocketUrl(
                    endpoint, nodeName, vmid, vncPort, password);

            Map<String, String> credentials = ctx.getCredentials();
            String apiToken = credentials != null ? credentials.get("apiToken") : null;
            if (apiToken != null && !apiToken.isBlank()) {
              String authorization =
                  apiToken.startsWith("PVEAPIToken=") ? apiToken : "PVEAPIToken=" + apiToken;
              return new VmConsoleConnectionInfo(
                  VmConsoleType.VNC,
                  apiHost,
                  vncPort,
                  password,
                  true,
                  null,
                  wsUrl,
                  null,
                  null,
                  authorization);
            }

            if (credentials == null || credentials.isEmpty()) {
              throw new IllegalStateException(
                  "Proxmox provider credentials are required for console (username/password or apiToken)");
            }
            ProxmoxStorageUploader uploader = new ProxmoxStorageUploader();
            ProxmoxStorageUploader.PveAuthSession pveSession =
                uploader.authenticate(endpoint, credentials);
            String cookie = "PVEAuthCookie=" + pveSession.pveAuthCookie();
            return new VmConsoleConnectionInfo(
                VmConsoleType.VNC,
                apiHost,
                vncPort,
                password,
                true,
                null,
                wsUrl,
                cookie,
                pveSession.csrfToken(),
                null);
          } catch (Exception e) {
            logger.error(
                "Failed to obtain Proxmox VNC proxy for vm {}: {}",
                request.externalId(),
                e.getMessage(),
                e);
            throw new IllegalStateException(
                "Failed to obtain console from Proxmox: " + e.getMessage(), e);
          }
        });
  }

  private String resolveConsoleHost(ProviderEntity provider, String nodeName) {
    List<NodeEntity> nodes = nodeRepository.findByProviderId(providerId);
    for (NodeEntity n : nodes) {
      if (nodeName.equals(n.getName()) || nodeName.equals(n.getExternalId())) {
        if (n.getIpAddresses() != null && !n.getIpAddresses().isEmpty()) {
          return n.getIpAddresses().getFirst();
        }
        break;
      }
    }
    return extractHost(provider.getEndpoint());
  }

  // ── Guest customization — QGA queries ────────────────────────────────────

  @Override
  public CompletableFuture<GuestAgentInfo> queryGuestAgent(String externalVmId) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) return GuestAgentInfo.unreachable();
            ProxmoxProviderContext ctx =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(ctx);
            String nodeName = resolveTargetNodeName(client, ctx);
            int vmid = Integer.parseInt(externalVmId);

            List<String> ips = new ArrayList<>();
            String hostname = null;
            String cloudInitStatus = null;

            // network-get-interfaces (PVE4J 0.1.x: no PveQemuVm#agent; use HTTP API path)
            try {
              Object ifaceResult =
                  client
                      .getHttpClient()
                      .get("nodes/" + nodeName + "/qemu/" + vmid + "/agent/network-get-interfaces")
                      .execute(Object.class);
              ips = parseProxmoxNetworkInterfaces(ifaceResult);
            } catch (Exception e) {
              logger.debug(
                  "Proxmox network-get-interfaces failed for {}: {}", externalVmId, e.getMessage());
              // QGA not yet reachable
              return GuestAgentInfo.unreachable();
            }

            // get-host-name
            try {
              Object hnResult =
                  client
                      .getHttpClient()
                      .get("nodes/" + nodeName + "/qemu/" + vmid + "/agent/get-host-name")
                      .execute(Object.class);
              if (hnResult != null) hostname = String.valueOf(hnResult);
            } catch (Exception ignored) {
            }

            return new GuestAgentInfo(ips, hostname, cloudInitStatus, true);
          } catch (Exception e) {
            logger.debug("Proxmox QGA query failed for {}: {}", externalVmId, e.getMessage());
            return GuestAgentInfo.unreachable();
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> detachCustomizationSeed(
      String externalVmId, String seedIsoPath) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) return VmOperationResult.failure("Provider not found");
            ProxmoxProviderContext ctx =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(ctx);
            String nodeName = resolveTargetNodeName(client, ctx);
            int vmid = Integer.parseInt(externalVmId);

            // Eject ide2 by issuing a VM config update (Proxmox REST: PUT
            // /nodes/{node}/qemu/{vmid}/config)
            try {
              client
                  .getNodes()
                  .get(nodeName)
                  .getQemu()
                  .get(vmid)
                  .updateConfigSync(PveQemuConfigUpdateOptions.builder().ide(2, "none,media=cdrom"))
                  .execute();
            } catch (Exception e) {
              logger.warn(
                  "Proxmox config update for seed detach failed (non-fatal): {}", e.getMessage());
            }
            logger.info("Detached customization seed CD-ROM from Proxmox VM {}", externalVmId);

            // Delete local seed file
            try {
              java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(seedIsoPath));
            } catch (Exception e) {
              logger.warn("Failed to delete seed ISO {}: {}", seedIsoPath, e.getMessage());
            }
            return new VmOperationResult(
                VmOperationResult.ResultType.SUCCESS, null, "Seed detached", null);
          } catch (Exception e) {
            logger.warn("Failed to detach Proxmox seed from {}: {}", externalVmId, e.getMessage());
            return VmOperationResult.failure(e.getMessage());
          }
        });
  }

  @SuppressWarnings("unchecked")
  private static List<String> parseProxmoxNetworkInterfaces(Object result) {
    List<String> ips = new ArrayList<>();
    if (result == null) return ips;
    String s = result.toString();
    int idx = 0;
    while ((idx = s.indexOf("ip-address=", idx)) >= 0) {
      idx += "ip-address=".length();
      int end = s.indexOf(',', idx);
      if (end < 0) end = s.indexOf('}', idx);
      if (end > idx) {
        String ip = s.substring(idx, end).trim().replaceAll("[\"']", "");
        if (!ip.startsWith("127.") && !ip.equals("::1")) {
          ips.add(ip);
        }
      }
      idx = Math.max(idx + 1, end);
    }
    return ips;
  }
}
