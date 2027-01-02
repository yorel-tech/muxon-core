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
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.AttachedDevice;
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
import com.yorel.muxon.providers.VmDeviceRequest;
import com.yorel.muxon.providers.VmDiskChangeRequest;
import com.yorel.muxon.providers.VmDiskSize;
import com.yorel.muxon.providers.VmInfo;
import com.yorel.muxon.providers.VmIsoAttachProviderRequest;
import com.yorel.muxon.providers.VmIsoDetachProviderRequest;
import com.yorel.muxon.providers.VmListRequest;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveCheckRequest;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.VmNicChangeRequest;
import com.yorel.muxon.providers.VmOperationRequest;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.VmResizeRequest;
import com.yorel.muxon.providers.VmResizeResult;
import com.yorel.muxon.providers.VmSnapshotRequest;
import com.yorel.muxon.providers.VmTemplateExportRequest;
import com.yorel.muxon.providers.VmTemplateExportResult;
import com.yorel.muxon.providers.VmTuning;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import fr.freshperf.pve4j.Proxmox;
import fr.freshperf.pve4j.entities.nodes.PveNodesIndex;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuConfigUpdateOptions;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuCreateOptions;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuIndex;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuStatus;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuVmVncProxy;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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

    return async(
        () -> {
          String uploadedSeedNode = null;
          try {
            ProxmoxProviderContext context = (ProxmoxProviderContext) request.providerContext();
            Proxmox client = getOrCreateClient(context);

            ProxmoxVmBuild build =
                ProxmoxVmBuild.connect(context.getClusterEndpoint(), context.getCredentials());
            ProxmoxVmBuild.Built built = build.earlier(request.vmId()).orElse(null);
            if (built == null) {
              PveQemuCreateOptions createOptions = buildQemuCreateOptions(request, context);
              String targetNode = resolveTargetNodeName(client, context);
              if (request.customizationSeed() != null) {
                // The create call below attaches it, so it has to be on the node first.
                ProxmoxFirstBoot.uploadSeed(
                    context.getClusterEndpoint(),
                    context.getCredentials(),
                    targetNode,
                    Path.of(request.customizationSeed().isoPath()),
                    ProxmoxFirstBoot.seedFileName(request.vmId()));
                uploadedSeedNode = targetNode;
              }
              built =
                  build.create(
                      context.getClusterEndpoint(),
                      targetNode,
                      vmRepository.findHeldNumbers(providerId),
                      () -> client.getCluster().getNextId().execute(),
                      vmid ->
                          client
                              .getNodes()
                              .get(targetNode)
                              .getQemu()
                              .create(vmid, createOptions)
                              .execute()
                              .getUpid());
            } else if (request.customizationSeed() != null) {
              uploadedSeedNode = built.node();
            }
            String nodeName = built.node();
            int nextVmId = built.vmid();
            String vmIdStr = String.valueOf(nextVmId);

            List<Long> diskSizes = VmDiskSize.diskSizesMb(request.spec(), 0);
            for (int i = 0; i < diskSizes.size(); i++) {
              if (request.diskImagePath(i) != null && diskSizes.get(i) > 0) {
                ProxmoxDiskResizer.connect(context.getClusterEndpoint(), context.getCredentials())
                    .growTo(nodeName, nextVmId, "scsi" + i, diskSizes.get(i));
              }
            }

            logger.info("Starting VM {} on node {}", nextVmId, nodeName);
            ProxmoxVmPowerControl.connect(context.getClusterEndpoint(), context.getCredentials())
                .start(nextVmId);
            VmInfo vmInfo = getVmInfoFromProxmox(client, nodeName, vmIdStr);

            logger.info("Successfully created VM {} with external ID: {}", request.vmId(), vmIdStr);

            return VmCreationResult.success(vmIdStr, vmInfo);

          } catch (Exception e) {
            Interruptions.rethrow(e);
            if (uploadedSeedNode != null) {
              // It can hold passwords, and no later step would remove it.
              deleteUploadedSeed(request, uploadedSeedNode);
            }
            logger.error(
                "Failed to create VM {} on Proxmox provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmCreationResult.failure(
                ProviderError.builder()
                    .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                    .message("Failed to create VM: " + reason(e, request.devices()))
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

  /** Proxmox names its mapping, which only its administrator knows. */
  static String reason(Exception failure, List<AttachedDevice> devices) {
    String message = String.valueOf(failure.getMessage());
    if (devices.isEmpty()) {
      return message;
    }
    String types =
        devices.stream().map(AttachedDevice::typeName).distinct().collect(Collectors.joining(", "));
    String missing =
        message.contains("Mapping.Use") || message.contains("/mapping/")
            ? " The Proxmox account needs the privilege Mapping.Use on the resource mapping."
            : "";
    return message + " The VM asks for devices of the type " + types + "." + missing;
  }

  private void deleteUploadedSeed(VmCreationRequest request, String node) {
    try {
      ProxmoxProviderContext context = (ProxmoxProviderContext) request.providerContext();
      ProxmoxFirstBoot.connect(context.getClusterEndpoint(), context.getCredentials())
          .deleteSeed(node, ProxmoxFirstBoot.seedFileName(request.vmId()));
    } catch (RuntimeException e) {
      logger.warn("Failed to delete the seed of VM {}: {}", request.vmId(), e.getMessage());
    }
  }

  @Override
  public CompletableFuture<VmDeletionResult> deleteVm(VmDeletionRequest request) {
    logger.info("Deleting VM {} from Proxmox provider {}", request.vmId(), providerId);

    return async(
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
            ProxmoxVmBuild build =
                ProxmoxVmBuild.connect(context.getClusterEndpoint(), context.getCredentials());
            build.awaitEarlierTask();
            int vmid = Integer.parseInt(vmId.trim());
            String nodeName = build.find(vmid).orElse(null);
            if (nodeName == null) {
              if (ProxmoxVmBuild.deletionBegan()) {
                return VmDeletionResult.success();
              }
              logger.warn("VM {} not found on any node", vmId);
              return VmDeletionResult.failure("VM not found");
            }

            try {
              build.powerOff(nodeName, vmid);
            } catch (ProxmoxApiException e) {
              // If it still runs, the deletion fails and says so.
              logger.debug("Could not stop VM {}: {}", vmId, e.getMessage());
            }

            ProxmoxFirstBoot.connect(context.getClusterEndpoint(), context.getCredentials())
                .deleteSeed(nodeName, ProxmoxFirstBoot.seedFileName(request.vmId()));

            build.delete(nodeName, vmid);

            logger.info(
                "Successfully deleted VM {} from Proxmox provider {}", request.vmId(), providerId);

            return VmDeletionResult.success();

          } catch (Exception e) {
            Interruptions.rethrow(e);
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
    return powerOperation("start", request, ProxmoxVmPowerControl::start);
  }

  @Override
  public CompletableFuture<VmOperationResult> stopVm(VmOperationRequest request) {
    return powerOperation("stop", request, ProxmoxVmPowerControl::stop);
  }

  @Override
  public CompletableFuture<VmOperationResult> restartVm(VmOperationRequest request) {
    return powerOperation("restart", request, ProxmoxVmPowerControl::restart);
  }

  @Override
  public CompletableFuture<VmOperationResult> suspendVm(VmOperationRequest request) {
    return powerOperation("suspend", request, ProxmoxVmPowerControl::suspend);
  }

  @Override
  public CompletableFuture<VmOperationResult> resumeVm(VmOperationRequest request) {
    return powerOperation("resume", request, ProxmoxVmPowerControl::resume);
  }

  private CompletableFuture<VmOperationResult> powerOperation(
      String operation,
      VmOperationRequest request,
      BiFunction<ProxmoxVmPowerControl, Integer, VmInfo> action) {
    logger.info("VM {} {} on Proxmox provider {}", request.vmId(), operation, providerId);

    return async(
        () -> {
          try {
            String externalId = request.externalVmId();
            if (externalId == null || externalId.isBlank()) {
              return VmOperationResult.failure("VM has no external ID (Proxmox VMID)");
            }
            Optional<ProviderEntity> provider = providerRepository.findById(providerId);
            if (provider.isEmpty()) {
              return VmOperationResult.failure("Provider not found");
            }
            ProxmoxVmPowerControl power =
                ProxmoxVmPowerControl.connect(
                    provider.get().getEndpoint(), provider.get().getConnectionCredentials());
            VmInfo vmInfo = action.apply(power, Integer.parseInt(externalId.trim()));
            logger.info(
                "VM {} {} finished on Proxmox provider {}", request.vmId(), operation, providerId);
            return VmOperationResult.success(vmInfo);
          } catch (Exception e) {
            Interruptions.rethrow(e);
            logger.error(
                "Failed to {} VM {} on Proxmox provider {}: {}",
                operation,
                request.vmId(),
                providerId,
                e.getMessage(),
                e);
            return powerFailure(operation, e);
          }
        });
  }

  /** The worker reports {@code message} to the user, so it is set alongside the typed error. */
  private static VmOperationResult powerFailure(String operation, Exception e) {
    String message = "Failed to " + operation + " VM: " + e.getMessage();
    ProxmoxApiException.Kind kind = e instanceof ProxmoxApiException api ? api.kind() : null;
    ProviderError.ErrorCode code =
        switch (kind) {
          case TIMEOUT -> ProviderError.ErrorCode.TIMEOUT;
          case NETWORK -> ProviderError.ErrorCode.NETWORK_ERROR;
          case AUTHENTICATION, FORBIDDEN -> ProviderError.ErrorCode.AUTHENTICATION_ERROR;
          case null, default -> ProviderError.ErrorCode.PROVIDER_ERROR;
        };
    VmOperationResult.ResultType type =
        switch (kind) {
          case TIMEOUT -> VmOperationResult.ResultType.TIMEOUT;
          case NOT_FOUND -> VmOperationResult.ResultType.NOT_FOUND;
          case null, default -> VmOperationResult.ResultType.FAILED;
        };
    ProviderError error =
        ProviderError.builder()
            .code(code)
            .message(message)
            .providerErrorCode("PROXMOX_ERROR")
            .retryable(e instanceof ProxmoxApiException api && api.retryable())
            .build();
    return new VmOperationResult(type, null, message, error);
  }

  @Override
  public CompletableFuture<VmResizeResult> resizeVm(VmResizeRequest request) {
    logger.info("VM {} resize on Proxmox provider {}", request.vmId(), providerId);
    return async(
        () -> {
          try {
            return dayTwo().resize(vmid(request.externalVmId()), request);
          } catch (RuntimeException e) {
            Interruptions.rethrow(e);
            logger.error("Failed to resize VM {}: {}", request.vmId(), e.getMessage(), e);
            return VmResizeResult.failure("Failed to resize VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> tuneVm(
      UUID vmId, String externalVmId, VmTuning tuning) {
    return async(
        () -> {
          try {
            dayTwo().tune(vmid(externalVmId), tuning);
            return VmOperationResult.success(null);
          } catch (RuntimeException e) {
            Interruptions.rethrow(e);
            return VmOperationResult.failure(e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> markVm(UUID vmId, String externalVmId) {
    return async(
        () -> {
          try {
            dayTwo().mark(vmid(externalVmId));
            return VmOperationResult.success(null);
          } catch (RuntimeException e) {
            Interruptions.rethrow(e);
            return VmOperationResult.failure(e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> createSnapshot(VmSnapshotRequest request) {
    return snapshotOperation(
        "snapshot",
        request,
        (vms, vmid) -> {
          vms.createSnapshot(vmid, request);
          return null;
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> deleteSnapshot(VmSnapshotRequest request) {
    return snapshotOperation(
        "delete the snapshot of",
        request,
        (vms, vmid) -> {
          vms.deleteSnapshot(vmid, request);
          return null;
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> revertSnapshot(VmSnapshotRequest request) {
    return snapshotOperation("revert", request, (vms, vmid) -> vms.revertSnapshot(vmid, request));
  }

  private CompletableFuture<VmOperationResult> snapshotOperation(
      String operation,
      VmSnapshotRequest request,
      BiFunction<ProxmoxVmDayTwo, Integer, VmInfo> action) {
    logger.info("VM {}: {} on Proxmox provider {}", request.vmId(), operation, providerId);
    return async(
        () -> {
          try {
            return VmOperationResult.success(action.apply(dayTwo(), vmid(request.externalVmId())));
          } catch (RuntimeException e) {
            Interruptions.rethrow(e);
            logger.error("Failed to {} VM {}: {}", operation, request.vmId(), e.getMessage(), e);
            return powerFailure(operation, e);
          }
        });
  }

  @Override
  public CompletableFuture<VmMoveCheck> checkMove(VmMoveCheckRequest request) {
    return async(
        () -> {
          try {
            return moves().check(vmid(request.externalVmId()), request.targets());
          } catch (RuntimeException e) {
            Interruptions.rethrow(e);
            logger.warn("Failed to check a move of VM {}: {}", request.vmId(), e.getMessage());
            return VmMoveCheck.impossible("Proxmox could not be asked: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmMoveResult> moveVm(VmMoveRequest request) {
    logger.info("Moving VM {} on Proxmox provider {}", request.vmId(), providerId);
    return async(
        () -> {
          try {
            return moves().move(vmid(request.externalVmId()), request);
          } catch (RuntimeException e) {
            Interruptions.rethrow(e);
            logger.error("Failed to move VM {}: {}", request.vmId(), e.getMessage(), e);
            return VmMoveResult.failed(null, e.getMessage());
          }
        });
  }

  private ProxmoxVmMoves moves() {
    ProviderEntity provider =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new IllegalStateException("Provider not found"));
    return ProxmoxVmMoves.connect(provider.getEndpoint(), provider.getConnectionCredentials());
  }

  private ProxmoxVmDayTwo dayTwo() {
    ProviderEntity provider =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new IllegalStateException("Provider not found"));
    return ProxmoxVmDayTwo.connect(provider.getEndpoint(), provider.getConnectionCredentials());
  }

  private static int vmid(String externalId) {
    if (externalId == null || externalId.isBlank()) {
      throw new IllegalStateException("VM has no external ID (Proxmox VMID)");
    }
    return Integer.parseInt(externalId.trim());
  }

  @Override
  public CompletableFuture<Optional<VmInfo>> getVmInfo(String externalVmId) {
    logger.debug("Getting VM info for {} on Proxmox provider {}", externalVmId, providerId);

    return async(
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

    return async(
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

    return async(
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

    return async(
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

  /** Runs the work on another thread, for the same command as the calling thread. */
  private static <T> CompletableFuture<T> async(Supplier<T> work) {
    CommandCheckpoint checkpoint = CommandCheckpoint.current();
    return CompletableFuture.supplyAsync(() -> checkpoint.during(work));
  }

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
    VmComputeSize size = VmComputeSize.fromSpec(request.spec());
    var builder =
        new QemuOptionsWithDevices(request.devices())
            .name(proxmoxName(request))
            .description(ProxmoxVmBuild.ownerNote(request.vmId()))
            .memory(size.memoryMb())
            .cores(size.cpus())
            .ostype("l26")
            .onboot(true)
            // Disk first: an empty disk falls through to the install ISO, and once installed it
            // boots, so the installer does not run again.
            .boot(request.installIso() == null ? "order=scsi0;net0" : "order=scsi0;ide0;net0")
            // The default LSI controller has no driver in current cloud images.
            .scsihw("virtio-scsi-pci");
    List<Long> diskSizes = VmDiskSize.diskSizesMb(request.spec(), DEFAULT_EMPTY_DISK_MB);
    for (int i = 0; i < diskSizes.size(); i++) {
      String classStorage = request.diskStorageName(i);
      builder =
          builder.scsi(
              i,
              buildDiskConfig(
                  classStorage != null ? classStorage : diskStoragePool,
                  // A storage picked by class can be of any type, so Proxmox picks its format.
                  classStorage != null ? null : diskFormat(diskStoragePool),
                  importSourcePool,
                  request.diskImagePath(i),
                  diskSizes.get(i)));
    }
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
    } else if (request.cpuModel() != null) {
      builder = builder.cpu(request.cpuModel());
    }
    if (!request.devices().stream().allMatch(AttachedDevice::isUsb)) {
      // Passing a device through as PCI Express needs it.
      builder = builder.machine("q35");
    }
    // Enable QEMU guest agent when requested (always needed with customization)
    if (request.enableGuestAgent() || request.customizationSeed() != null) {
      builder = builder.agent(true);
    }

    // Customization seed ISO on ide2 (ide2 reserved for seed; user ISOs start at ide3)
    if (request.customizationSeed() != null) {
      String seed = ProxmoxFirstBoot.seedVolumeId(ProxmoxFirstBoot.seedFileName(request.vmId()));
      builder = builder.ide(2, seed + ",media=cdrom");
    }

    if (request.installIso() != null) {
      builder = builder.ide(0, isoDevice(request.installIso().isoPath()));
    }

    // Other ISOs go on SATA, which has room for six.
    List<IsoAttachment> isos = request.isoAttachments();
    if (isos.size() > ProxmoxCdromSlots.SATA_SLOTS) {
      throw new IllegalArgumentException(
          "At most " + ProxmoxCdromSlots.SATA_SLOTS + " ISOs can be attached to a VM");
    }
    for (int i = 0; i < isos.size(); i++) {
      builder = builder.sata(i, isoDevice(isos.get(i).isoPath()));
    }
    return builder.build();
  }

  private static String isoDevice(String providerRelativePath) {
    return ProxmoxCdromSlots.isoVolumeId(providerRelativePath) + ",media=cdrom";
  }

  /**
   * The VM's own name, reduced to what Proxmox accepts (a DNS name). Falls back to part of the VM's
   * id when nothing usable is left.
   */
  static String proxmoxName(VmCreationRequest request) {
    return proxmoxName(
        request.metadata() == null ? null : request.metadata().get("name"), request.vmId());
  }

  /** The name Proxmox shows for a VM that Muxon creates with this name and ID. */
  public static String proxmoxName(String requested, UUID vmId) {
    String name =
        requested == null
            ? ""
            : requested.trim().replaceAll("[^A-Za-z0-9-]+", "-").replaceAll("-{2,}", "-");
    name = name.substring(0, Math.min(name.length(), 63)).replaceAll("^-+|-+$", "");
    return name.isEmpty() ? "vm-" + vmId.toString().substring(0, 8) : name;
  }

  /** Size of a new empty disk when the VM's spec does not give one. */
  private static final long DEFAULT_EMPTY_DISK_MB = 32 * 1024L;

  private static String diskFormat(String storage) {
    return storage != null && storage.toLowerCase(Locale.ROOT).contains("lvm") ? "raw" : "qcow2";
  }

  private String buildDiskConfig(
      String diskStoragePool,
      String format,
      String importSourceStorage,
      String imagePath,
      long sizeMb) {
    // With import-from, 0 means "as large as the source image"; createVm grows the disk afterwards.
    // The size is in GiB and may have decimals.
    String sizeGib =
        imagePath != null
            ? "0"
            : BigDecimal.valueOf(sizeMb).divide(BigDecimal.valueOf(1024)).toPlainString();
    String base = diskStoragePool + ":" + sizeGib + (format == null ? "" : ",format=" + format);
    if (imagePath != null) {
      String importVolId = resolveProxmoxImportFromVolumeId(importSourceStorage, imagePath.trim());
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
    return isoOperation(
        "attach",
        request.externalVmId(),
        (slots, node, vmid) ->
            slots.attach(node, vmid, ProxmoxCdromSlots.isoVolumeId(request.isoPath())));
  }

  @Override
  public CompletableFuture<VmOperationResult> detachIso(VmIsoDetachProviderRequest request) {
    return isoOperation(
        "detach",
        request.externalVmId(),
        (slots, node, vmid) -> slots.detach(node, vmid, request.deviceName()));
  }

  private interface IsoChange {
    void apply(ProxmoxCdromSlots slots, String node, int vmid);
  }

  private CompletableFuture<VmOperationResult> isoOperation(
      String verb, String externalVmId, IsoChange change) {
    return async(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) return VmOperationResult.failure("Provider not found");
            ProxmoxProviderContext ctx =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            String node = findVmNode(getOrCreateClient(ctx), externalVmId);
            if (node == null) return VmOperationResult.failure("VM not found");
            change.apply(
                ProxmoxCdromSlots.connect(ctx.getClusterEndpoint(), ctx.getCredentials()),
                node,
                Integer.parseInt(externalVmId));
            return new VmOperationResult(
                VmOperationResult.ResultType.SUCCESS, null, "ISO " + verb + "ed", null);
          } catch (Exception e) {
            Interruptions.rethrow(e);
            logger.warn("ISO {} failed on VM {}: {}", verb, externalVmId, e.getMessage());
            return VmOperationResult.failure("ISO " + verb + " failed: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> addDisk(VmDiskChangeRequest request) {
    return deviceOperation(
        "Disk add",
        request.externalVmId(),
        (devices, node, vmid) ->
            devices.addDisk(node, vmid, request.slot(), request.sizeMb(), request.storageName()));
  }

  @Override
  public CompletableFuture<VmOperationResult> removeDisk(VmDiskChangeRequest request) {
    return deviceOperation(
        "Disk removal",
        request.externalVmId(),
        (devices, node, vmid) -> devices.removeDisk(node, vmid, request.slot()));
  }

  @Override
  public CompletableFuture<VmOperationResult> addNic(VmNicChangeRequest request) {
    return deviceOperation(
        "Network card add",
        request.externalVmId(),
        (devices, node, vmid) ->
            devices.addNic(
                node, vmid, request.slot(), ProxmoxNicRenderer.render(request.attachment())));
  }

  @Override
  public CompletableFuture<VmOperationResult> removeNic(VmNicChangeRequest request) {
    return deviceOperation(
        "Network card removal",
        request.externalVmId(),
        (devices, node, vmid) -> devices.removeNic(node, vmid, request.slot()));
  }

  @Override
  public CompletableFuture<VmOperationResult> addDevice(VmDeviceRequest request) {
    AtomicInteger number = new AtomicInteger();
    return deviceOperation(
            "Device add",
            request.externalVmId(),
            List.of(request.device()),
            (devices, node, vmid) -> number.set(devices.addDevice(node, vmid, request.device())))
        .thenApply(
            result ->
                result.vmInfo() == null
                    ? result
                    : VmOperationResult.success(
                        VmInfo.builder()
                            .externalVmId(request.externalVmId())
                            .metadata(
                                Map.of(
                                    "node",
                                    result.vmInfo().metadata().get("node"),
                                    VmDeviceRequest.NUMBER,
                                    String.valueOf(number.get())))
                            .build()));
  }

  @Override
  public CompletableFuture<VmOperationResult> removeDevice(VmDeviceRequest request) {
    return deviceOperation(
        "Device removal",
        request.externalVmId(),
        List.of(request.device()),
        (devices, node, vmid) -> devices.removeDevice(node, vmid, request.device()));
  }

  private interface DeviceChange {
    void apply(ProxmoxVmDevices devices, String node, int vmid);
  }

  private CompletableFuture<VmOperationResult> deviceOperation(
      String what, String externalVmId, DeviceChange change) {
    return deviceOperation(what, externalVmId, List.of(), change);
  }

  private CompletableFuture<VmOperationResult> deviceOperation(
      String what, String externalVmId, List<AttachedDevice> attached, DeviceChange change) {
    return async(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) return VmOperationResult.failure("Provider not found");
            ProxmoxProviderContext ctx =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            String node = findVmNode(getOrCreateClient(ctx), externalVmId);
            if (node == null) return VmOperationResult.failure("VM not found");
            change.apply(
                ProxmoxVmDevices.connect(ctx.getClusterEndpoint(), ctx.getCredentials()),
                node,
                Integer.parseInt(externalVmId));
            VmInfo info =
                VmInfo.builder().externalVmId(externalVmId).metadata(Map.of("node", node)).build();
            return VmOperationResult.success(info);
          } catch (Exception e) {
            Interruptions.rethrow(e);
            logger.warn("{} failed on VM {}: {}", what, externalVmId, e.getMessage());
            return VmOperationResult.failure(what + " failed: " + reason(e, attached));
          }
        });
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
    return async(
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
            // The node that issued the ticket, or another one that works by now.
            String endpoint =
                ProxmoxAddresses.of(provider.getEndpoint(), ctx.getCredentials())
                    .current()
                    .endpoint();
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
    return async(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) return GuestAgentInfo.unreachable();
            ProxmoxProviderContext ctx =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            String nodeName = findVmNode(getOrCreateClient(ctx), externalVmId);
            if (nodeName == null) return GuestAgentInfo.unreachable();
            return ProxmoxFirstBoot.connect(ctx.getClusterEndpoint(), ctx.getCredentials())
                .query(nodeName, Integer.parseInt(externalVmId));
          } catch (Exception e) {
            logger.debug("Proxmox QGA query failed for {}: {}", externalVmId, e.getMessage());
            return GuestAgentInfo.unreachable();
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> detachCustomizationSeed(
      String externalVmId, String seedIsoPath) {
    return async(
        () -> {
          try {
            Optional<ProviderEntity> providerOpt = providerRepository.findById(providerId);
            if (providerOpt.isEmpty()) return VmOperationResult.failure("Provider not found");
            ProxmoxProviderContext ctx =
                new ProxmoxProviderContext(providerOpt.get(), "pve-node-01", "1", "local-lvm");
            Proxmox client = getOrCreateClient(ctx);
            String nodeName = findVmNode(client, externalVmId);
            if (nodeName == null) return VmOperationResult.failure("VM not found");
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

            // Remove the uploaded copy. The local file is named after the VM.
            String vmUuid =
                Path.of(seedIsoPath).getFileName().toString().replaceFirst("\\.iso$", "");
            ProxmoxFirstBoot.connect(ctx.getClusterEndpoint(), ctx.getCredentials())
                .deleteSeed(nodeName, ProxmoxFirstBoot.seedFileName(UUID.fromString(vmUuid)));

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
}
