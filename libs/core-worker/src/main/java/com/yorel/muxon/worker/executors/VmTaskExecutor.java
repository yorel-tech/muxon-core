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
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.customization.ScriptFetcher;
import com.yorel.muxon.customization.iso.SeedIsoBuilder;
import com.yorel.muxon.customization.model.InstallSpec;
import com.yorel.muxon.customization.model.LinuxCustomizationSpec;
import com.yorel.muxon.customization.model.VmCustomizationSpec;
import com.yorel.muxon.customization.model.WindowsCustomizationSpec;
import com.yorel.muxon.customization.renderer.CustomizationRenderer;
import com.yorel.muxon.customization.renderer.CustomizationRendererFactory;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.SecurityGroupRuleEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VmSnapshotEntity;
import com.yorel.muxon.db.placement.DiskStorageNames;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmDevice;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.db.repository.SecurityGroupRuleRepository;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.providers.CustomizationSeed;
import com.yorel.muxon.providers.IsoAttachment;
import com.yorel.muxon.providers.ProviderContext;
import com.yorel.muxon.providers.VmConsoleConnectionInfo;
import com.yorel.muxon.providers.VmConsoleRequest;
import com.yorel.muxon.providers.VmCreationRequest;
import com.yorel.muxon.providers.VmCreationResult;
import com.yorel.muxon.providers.VmDeletionRequest;
import com.yorel.muxon.providers.VmDeletionResult;
import com.yorel.muxon.providers.VmDeviceRequest;
import com.yorel.muxon.providers.VmDiskChangeRequest;
import com.yorel.muxon.providers.VmIsoAttachProviderRequest;
import com.yorel.muxon.providers.VmIsoDetachProviderRequest;
import com.yorel.muxon.providers.VmNicChangeRequest;
import com.yorel.muxon.providers.VmOperationRequest;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.VmResizeRequest;
import com.yorel.muxon.providers.VmResizeResult;
import com.yorel.muxon.providers.VmSnapshotRequest;
import com.yorel.muxon.providers.VmTemplateExportRequest;
import com.yorel.muxon.providers.VmTemplateExportResult;
import com.yorel.muxon.providers.backup.RestoredVm;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry;
import com.yorel.muxon.providers.proxmox.ProxmoxApiClient;
import com.yorel.muxon.providers.proxmox.ProxmoxFirewallAdmin;
import com.yorel.muxon.providers.proxmox.ProxmoxNetworkProvider;
import com.yorel.muxon.providers.proxmox.ProxmoxNicRenderer;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupApplier;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.Policy;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.RuleIntent;
import com.yorel.muxon.spi.queue.CommandInterruptedException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import com.yorel.muxon.spi.queue.VmConsoleResolvePayloadKeys;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.support.ContentItemResolution;
import com.yorel.muxon.worker.support.GuestSecrets;
import com.yorel.muxon.worker.wiring.NodeBuildSlots;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Executes VM tasks claimed from the {@link CommandQueue}.
 *
 * <p><strong>Dependency rules for the worker module:</strong>
 *
 * <ul>
 *   <li>{@link VmRepository} — READ-ONLY (current state checks). No {@code save()} calls.
 *   <li>{@link ContentItemRepository} — READ-ONLY for path resolution. {@code save()} only for
 *       content-item status after template export (to be replaced with entity event in a future
 *       iteration once content item events are handled).
 *   <li>{@link QueueEntryRepository} — used only for the console-resolve special case (result
 *       written back into the command payload so core-services can poll for it).
 *   <li>No {@code JobRepository} access whatsoever.
 * </ul>
 *
 * <p>All VM entity state changes are communicated through {@link EntityEventQueue}. Task lifecycle
 * (started / completed / failed) is communicated through {@link TaskEventQueue}.
 *
 * <p>The events about a VM are held back until the command ends and are stored together with its
 * end, under the claim of this worker.
 */
@Service
public class VmTaskExecutor {

  private static final Logger log = LoggerFactory.getLogger(VmTaskExecutor.class);

  @Autowired private CommandQueue commandQueue;
  @Autowired private TransactionOperations transactions;
  @Autowired private TaskEventQueue taskEventQueue;
  @Autowired private EntityEventQueue entityEventQueue;

  // READ-ONLY: current state queries only
  @Autowired private VmRepository vmRepository;
  @Autowired private ContentItemRepository contentItemRepository;
  @Autowired private QueueEntryRepository queueEntryRepository;
  @Autowired private JobRepository jobRepository;

  @Autowired private StorageOverrideRepository storageOverrideRepository;

  @Autowired private VmSnapshotRepository vmSnapshotRepository;

  @Autowired private TenantAwareVmProviderRegistry providerRegistry;

  @Autowired private PlacementStore placementStore;
  @Autowired private NodeBuildSlots nodeBuildSlots;
  @Autowired private VmBackupCommands backupCommands;
  @Autowired private VmMoveCommands moveCommands;
  @Autowired private ExclusiveWork exclusiveWork;

  @Autowired(required = false)
  private SubnetRepository subnetRepository;

  @Autowired(required = false)
  private TenantAwareNetworkProviderRegistry networkProviders;

  @Autowired(required = false)
  private SecurityGroupRuleRepository securityGroupRuleRepository;

  @Autowired(required = false)
  private SecurityGroupAddressSource securityGroupAddressSource;

  @Autowired private ObjectMapper objectMapper;

  @Autowired(required = false)
  private com.yorel.muxon.db.repository.NodeRepository nodeRepository;

  /** Base directory for seed ISO artifacts; e.g. /var/lib/muxon/seeds */
  @Value("${muxon.customization.seed-storage-path:/var/lib/muxon/seeds}")
  private String seedStoragePath;

  @Value("${muxon.customization.content-storage-path:/var/lib/muxon/content}")
  private String contentStoragePath;

  /** Younger seeds may belong to a VM whose creation has not been stored yet. */
  private static final Duration SEED_MIN_AGE = Duration.ofMinutes(10);

  /** How Proxmox refuses a change while it backs the VM up. */
  private static final Pattern BACKUP_LOCK = Pattern.compile("is locked \\(backup\\)");

  static final String BACKUP_RUNS = "A backup of this VM is running. Try again when it is done.";

  private static final Set<String> CHANGE_FAILED =
      Set.of(EntityEventTypes.VM_OPERATION_FAILED, EntityEventTypes.VM_DELETION_FAILED);

  private record VmEvent(String type, UUID vmId, Map<String, Object> payload) {}

  /** What there is to report about each running command, by command ID. */
  private final Map<UUID, List<VmEvent>> unreported = new ConcurrentHashMap<>();

  private final SeedIsoBuilder seedIsoBuilder = new SeedIsoBuilder();
  private final ScheduledExecutorService customizationScheduler =
      Executors.newScheduledThreadPool(
          4,
          r -> {
            Thread t = new Thread(r, "gc-monitor");
            t.setDaemon(true);
            return t;
          });

  public void execute(CommandMessage entry) {
    String queueType = entry.queueType();
    if (log.isDebugEnabled()) {
      log.debug(
          "VM task start: commandId={}, queueType={}, entityId={}, correlationId={}, payloadKeys={}",
          entry.id(),
          queueType,
          entry.entityId(),
          entry.correlationId(),
          entry.payload() != null ? entry.payload().keySet() : List.of());
    }
    try {
      publishTaskStarted(entry);
      switch (queueType) {
        case "VM_CREATE_COMMAND" -> processVmCreateCommand(entry);
        case "VM_START_COMMAND" -> processVmStartCommand(entry);
        case "VM_STOP_COMMAND" -> processVmStopCommand(entry);
        case "VM_RESTART_COMMAND" -> processVmRestartCommand(entry);
        case "VM_SUSPEND_COMMAND" -> processVmSuspendCommand(entry);
        case "VM_RESUME_COMMAND" -> processVmResumeCommand(entry);
        case "VM_DELETE_COMMAND" -> processVmDeleteCommand(entry);
        case "VM_ATTACH_ISO_COMMAND" -> processVmAttachIsoCommand(entry);
        case "VM_DETACH_ISO_COMMAND" -> processVmDetachIsoCommand(entry);
        case "VM_PUBLISH_TEMPLATE_COMMAND" -> processVmPublishTemplateCommand(entry);
        case VmQueueCommands.MOVE -> processMoveCommand(entry);
        case "VM_DEVICE_CHANGE_COMMAND" -> processVmDeviceChangeCommand(entry);
        case VmQueueCommands.RESIZE -> processVmResizeCommand(entry);
        case VmQueueCommands.SNAPSHOT_CREATE ->
            processSnapshotCommand(entry, SnapshotAction.CREATE);
        case VmQueueCommands.SNAPSHOT_DELETE ->
            processSnapshotCommand(entry, SnapshotAction.DELETE);
        case VmQueueCommands.SNAPSHOT_REVERT ->
            processSnapshotCommand(entry, SnapshotAction.REVERT);
        case VmQueueCommands.BACKUP, VmQueueCommands.BACKUP_DELETE, VmQueueCommands.RESTORE ->
            processBackupCommand(entry);
        case VmQueueCommands.CONSOLE_RESOLVE -> processVmConsoleResolveCommand(entry);
        default -> {
          log.warn("Unknown VM queue type: {}", queueType);
          failTask(entry, "Unknown queue type: " + queueType);
        }
      }
    } catch (Exception e) {
      Interruptions.rethrow(e);
      log.error("Error executing task {} ({}): {}", entry.id(), queueType, e.getMessage(), e);
      failTask(entry, e.getMessage());
    } finally {
      unreported.remove(entry.id());
    }
  }

  // ── VM Create ──────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmCreateCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    Optional<ProviderContext> contextOpt;
    try {
      contextOpt = providerRegistry.createContextForNewVm(vm.getTenantDatacenterGrantId(), vmId);
    } catch (NoNodeFitsException e) {
      log.warn("VM {} is not created: {}", vmId, e.getMessage());
      failCreation(entry, vmId, NoNodeFitsException.CODE, e.getMessage());
      return;
    }
    if (contextOpt.isEmpty()) {
      log.debug(
          "VM create: no provider context for grantId={} vmId={}",
          vm.getTenantDatacenterGrantId(),
          vmId);
      failCreation(entry, vmId, "PROVIDER_UNAVAILABLE", "Failed to create provider context");
      return;
    }
    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElse(null);
    if (provider == null) {
      log.debug(
          "VM create: no VmProvider bean for grantId={} vmId={}",
          vm.getTenantDatacenterGrantId(),
          vmId);
      failCreation(entry, vmId, "PROVIDER_UNAVAILABLE", "No provider available for datacenter");
      return;
    }

    // Resolve spec — prefer payload (already enriched by gRPC request), fallback to VM entity
    String specJson = vm.getSpec();
    boolean specFromPayload = false;
    if (specJson == null || specJson.isEmpty()) {
      Object specPayload = entry.payload() != null ? entry.payload().get("specJson") : null;
      specJson = specPayload instanceof String s ? s : "{}";
      specFromPayload = specPayload instanceof String;
    }

    String sourceImagePath = null;
    List<String> extraDiskImagePaths = List.of();
    String sourceImageResolution = "none";
    List<IsoAttachment> isoAttachments = new ArrayList<>();
    InstallSpec install = null;
    IsoAttachment installIso = null;
    try {
      install = readInstall(vm);
      if (install != null && install.isoItemId() != null) {
        installIso = isoAttachment(install.isoItemId());
      }

      // Prefer sourceImagePath from payload (passed by gRPC request)
      Object payloadPath = entry.payload() != null ? entry.payload().get("sourceImagePath") : null;
      if (payloadPath != null && !payloadPath.toString().isBlank()) {
        sourceImagePath = payloadPath.toString();
        sourceImageResolution = "payload.sourceImagePath";
      } else if (vm.getContentItemId() != null) {
        ContentItemEntity tpl =
            contentItemRepository
                .findById(vm.getContentItemId())
                .orElseThrow(
                    () ->
                        new IllegalStateException("Template not found: " + vm.getContentItemId()));
        ContentItemResolution.assertAvailableTemplate(tpl);
        List<String> images = ContentItemResolution.templateDiskImagePaths(tpl);
        sourceImagePath = images.getFirst();
        extraDiskImagePaths = images.subList(1, images.size());
        sourceImageResolution = "contentItem.template:" + vm.getContentItemId();
      }

      Object rawIsos = entry.payload() != null ? entry.payload().get("isoContentItemIds") : null;
      if (rawIsos instanceof List<?> list) {
        for (Object o : list) {
          if (o == null) continue;
          isoAttachments.add(isoAttachment(UUID.fromString(o.toString())));
        }
      }
    } catch (Exception e) {
      Interruptions.rethrow(e);
      log.error("Content resolution failed for VM {}: {}", vmId, e.getMessage());
      publishEntityEvent(
          EntityEventTypes.VM_CREATION_FAILED,
          vmId,
          entry.id(),
          Map.of("error_code", "CONTENT_RESOLUTION_FAILED", "message", e.getMessage()));
      failTask(entry, e.getMessage());
      return;
    }

    // ── Guest customization seed ────────────────────────────────────────────
    CustomizationSeed customizationSeed = null;
    VmCustomizationSpec customizationSpec = null;
    InstallSpec.AnswerFile answerFile = install == null ? null : install.answerFile();
    Path seedPath = Path.of(seedStoragePath, vmId.toString() + ".iso");
    try {
      if (answerFile != null) {
        String label = answerFile.format().volumeLabel();
        seedIsoBuilder.build(
            Map.of(answerFile.format().fileName(), EncryptionUtil.decrypt(answerFile.content())),
            label,
            seedPath);
        customizationSeed =
            new CustomizationSeed(seedPath.toAbsolutePath().toString(), label, "linux");
        log.info("Answer disk built for VM {}: {}", vmId, seedPath);
      } else if (vm.getCustomization() != null && !vm.getCustomization().isBlank()) {
        // Read from the VM row, where the secrets are encrypted, rather than from the job.
        customizationSpec =
            objectMapper.readValue(vm.getCustomization(), VmCustomizationSpec.class);
        GuestSecrets.decrypt(customizationSpec);
        // Resolve script content items from content library
        resolveScripts(customizationSpec);
        // Render + build the seed ISO
        CustomizationRenderer renderer = CustomizationRendererFactory.forSpec(customizationSpec);
        Map<String, String> seedFiles =
            renderer.render(vmId.toString(), vm.getName(), customizationSpec);
        seedIsoBuilder.build(seedFiles, renderer.volumeLabel(), seedPath);
        customizationSeed =
            new CustomizationSeed(
                seedPath.toAbsolutePath().toString(),
                renderer.volumeLabel(),
                customizationSpec.getOsFamily());
        log.info("Seed ISO built for VM {}: {}", vmId, seedPath);
      }
    } catch (Exception e) {
      Interruptions.rethrow(e);
      log.error("Customization seed build failed for VM {}: {}", vmId, e.getMessage(), e);
      publishEntityEvent(
          EntityEventTypes.VM_CREATION_FAILED,
          vmId,
          entry.id(),
          Map.of("error_code", "CUSTOMIZATION_SEED_FAILED", "message", e.getMessage()));
      failTask(entry, "Customization seed build failed: " + e.getMessage());
      return;
    }

    String requestId = correlationId(entry);
    ProviderContext createContext = contextOpt.get();
    List<ResolvedNicAttachment> nicAttachments;
    VmCreationResult result;
    try {
      List<VmNicPlanner.NicIntent> nicIntents =
          VmNicPlanner.readIntents(readSpec(specJson), vm.getSubnetId());
      for (VmNicPlanner.NicIntent intent : nicIntents) {
        if (intent.subnetId() == null) {
          log.warn("Deprecated legacy NIC on VM {}: request has no subnetId", vmId);
        }
      }
      nicAttachments =
          nicIntents.isEmpty()
              ? List.of()
              : VmNicPlanner.resolveAll(
                  nicIntents,
                  selectedNode(createContext),
                  this::eligibleNodes,
                  this::resolveSubnetNic);
      UUID requestSubnetId =
          nicIntents.stream()
              .map(VmNicPlanner.NicIntent::subnetId)
              .filter(Objects::nonNull)
              .findFirst()
              .orElse(null);
      VmCreationRequest createRequest =
          VmCreationRequest.builder()
              .vmId(vmId)
              .spec(specJson)
              .metadata(vm.getName() == null ? Map.of() : Map.of("name", vm.getName()))
              .providerContext(createContext)
              .correlationId(requestId)
              .sourceImagePath(sourceImagePath)
              .extraDiskImagePaths(extraDiskImagePaths)
              .isoAttachments(isoAttachments)
              .installIso(installIso)
              .customizationSeed(customizationSeed)
              .enableGuestAgent(customizationSeed != null)
              .subnetId(requestSubnetId)
              .nicAttachments(nicAttachments)
              .diskStorageNames(
                  DiskStorageNames.resolve(
                      readSpec(specJson), provider.id(), storageOverrideRepository))
              .cpuModel(placementStore.cpuModelOf(vmId))
              .devices(placementStore.devicesOf(vmId))
              .build();

      if (log.isDebugEnabled()) {
        log.debug(
            "VM create resolved: vmId={}, providerId={}, grantId={}, specSource={}, specJsonChars={}, "
                + "sourceImageResolution={}, sourceImagePath={}, isoAttachmentCount={}, "
                + "providerContextSummary={}",
            vmId,
            provider.id(),
            vm.getTenantDatacenterGrantId(),
            specFromPayload ? "queuePayload" : "vmEntity",
            specJson != null ? specJson.length() : 0,
            sourceImageResolution,
            sourceImagePath,
            isoAttachments.size(),
            summarizeProviderContext(contextOpt.get()));
      }
      log.info("Creating VM {} with provider {}", vmId, provider.id());
      result =
          nodeBuildSlots.build(
              createContext.getMetadata().get("providerId") + "/" + selectedNode(createContext),
              () -> provider.createVm(createRequest).join());
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      log.error("Creating VM {} failed: {}", vmId, e.getMessage(), e);
      if (customizationSeed != null) {
        deleteLocalSeed(Path.of(customizationSeed.isoPath()));
      }
      // Without the event the VM would stay in PENDING.
      failCreation(entry, vmId, "CREATION_FAILED", String.valueOf(e.getMessage()));
      return;
    }

    if (result.resultType() == VmCreationResult.ResultType.SUCCESS) {
      Map<String, Object> payload = new HashMap<>();
      payload.put("external_id", result.externalVmId());
      if (result.vmInfo() != null) {
        if (result.vmInfo().ipAddresses() != null) {
          payload.put("ip_addresses", result.vmInfo().ipAddresses());
        }
        if (result.vmInfo().hostname() != null) payload.put("hostname", result.vmInfo().hostname());
      }
      if (provider.id() != null) payload.put("provider_id", provider.id());
      UUID nodeId = placedNodeId(createContext, result);
      if (nodeId != null) payload.put("node_id", nodeId.toString());
      if (customizationSeed != null) {
        payload.put("customizationSeedPath", customizationSeed.isoPath());
      }
      RuntimeException policyError = null;
      try {
        enforceFirewall(createContext, result, nicAttachments);
      } catch (RuntimeException e) {
        policyError = e;
      }
      if (VmFirewallActivation.eventType(policyError).equals(EntityEventTypes.VM_CREATION_FAILED)) {
        log.warn("Firewall policy failed for VM {}: {}", vmId, policyError.getMessage());
        publishEntityEvent(
            EntityEventTypes.VM_CREATION_FAILED,
            vmId,
            entry.id(),
            Map.of(
                "error_code",
                VmFirewallActivation.FAILURE_CODE,
                "message",
                String.valueOf(policyError.getMessage())));
        failTask(entry, policyError.getMessage());
        return;
      }
      publishEntityEvent(EntityEventTypes.VM_CREATED, vmId, entry.id(), payload);

      completeTask(entry);

      // Launch async customization monitor if a seed was built
      if (customizationSeed != null && result.externalVmId() != null) {
        String expectedHostname =
            customizationSpec != null ? customizationSpec.getHostname() : null;
        if ((expectedHostname == null || expectedHostname.isBlank()) && vm.getName() != null) {
          expectedHostname = vm.getName();
        }
        boolean isWindows = customizationSeed.isWindows();
        GuestCustomizationMonitor monitor =
            new GuestCustomizationMonitor(
                vmId,
                result.externalVmId(),
                customizationSeed.isoPath(),
                expectedHostname,
                isWindows,
                provider,
                entityEventQueue,
                objectMapper,
                customizationScheduler,
                exclusiveWork);
        if (answerFile != null) {
          monitor.installing(GuestCustomizationMonitor.INSTALL_TIMEOUT);
        }
        monitor.start();
      }
    } else {
      String errorMsg =
          result.message() != null
              ? result.message()
              : (result.error() != null ? result.error().message() : "VM creation failed");
      publishEntityEvent(
          EntityEventTypes.VM_CREATION_FAILED,
          vmId,
          entry.id(),
          Map.of("error_code", "PROVIDER_ERROR", "message", errorMsg));
      if (customizationSeed != null) {
        deleteLocalSeed(Path.of(customizationSeed.isoPath()));
      }
      failTask(entry, errorMsg);
    }
  }

  private void failCreation(CommandMessage entry, UUID vmId, String errorCode, String message) {
    publishEntityEvent(
        EntityEventTypes.VM_CREATION_FAILED,
        vmId,
        entry.id(),
        Map.of("error_code", errorCode, "message", message));
    failTask(entry, message);
  }

  private InstallSpec readInstall(VmEntity vm) {
    String json = vm.getInstall();
    return json == null || json.isBlank() ? null : objectMapper.readValue(json, InstallSpec.class);
  }

  private IsoAttachment isoAttachment(UUID isoId) {
    ContentItemEntity item =
        contentItemRepository
            .findById(isoId)
            .orElseThrow(() -> new IllegalStateException("ISO not found: " + isoId));
    ContentItemResolution.assertAvailableIso(item);
    return ContentItemResolution.toIsoAttachment(item);
  }

  private void deleteLocalSeed(Path seed) {
    try {
      Files.deleteIfExists(seed);
    } catch (IOException e) {
      log.warn("Failed to delete seed ISO {}: {}", seed, e.getMessage());
    }
  }

  /**
   * Watches the VMs in customization that no worker watches, because it was stopped or died.
   * Otherwise a seed or answer disk, which can hold passwords, would stay attached to its VM.
   */
  @Scheduled(fixedDelay = 60_000)
  public void resumeCustomizationMonitors() {
    for (VmEntity vm : vmRepository.findByCustomizationSeedPathIsNotNullAndExternalIdIsNotNull()) {
      try {
        resumeMonitor(vm);
      } catch (RuntimeException e) {
        log.warn("Could not resume monitoring VM {}: {}", vm.getId(), e.getMessage());
      }
    }
    removeLeftSeeds();
  }

  /** When another worker finished a customization, the seed is still in the folder of this one. */
  private void removeLeftSeeds() {
    Path folder = Path.of(seedStoragePath);
    if (!Files.isDirectory(folder)) {
      return;
    }
    Instant recent = Instant.now().minus(SEED_MIN_AGE);
    try (DirectoryStream<Path> seeds = Files.newDirectoryStream(folder, "*.iso")) {
      for (Path seed : seeds) {
        if (Files.getLastModifiedTime(seed).toInstant().isBefore(recent) && !stillNeeded(seed)) {
          log.info("Deleting seed ISO {} that no VM uses any more", seed);
          deleteLocalSeed(seed);
        }
      }
    } catch (IOException e) {
      log.warn("Could not look for seed ISOs that were left over: {}", e.getMessage());
    }
  }

  private boolean stillNeeded(Path seed) {
    String name = seed.getFileName().toString();
    UUID vmId;
    try {
      vmId = UUID.fromString(name.substring(0, name.length() - ".iso".length()));
    } catch (IllegalArgumentException e) {
      return true; // not one of ours
    }
    return vmRepository
        .findById(vmId)
        .filter(vm -> vm.getStatus() != VmStatus.DELETED && vm.getStatus() != VmStatus.ERROR)
        .filter(vm -> vm.getExternalId() == null || vm.getCustomizationSeedPath() != null)
        .isPresent();
  }

  private void resumeMonitor(VmEntity vm) {
    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElse(null);
    if (provider == null) {
      log.warn("No provider to resume monitoring VM {}", vm.getId());
      return;
    }
    InstallSpec install = readInstall(vm);
    VmCustomizationSpec spec =
        vm.getCustomization() == null
            ? null
            : objectMapper.readValue(vm.getCustomization(), VmCustomizationSpec.class);
    String hostname = spec == null ? null : spec.getHostname();
    GuestCustomizationMonitor monitor =
        new GuestCustomizationMonitor(
            vm.getId(),
            vm.getExternalId(),
            vm.getCustomizationSeedPath(),
            hostname == null || hostname.isBlank() ? vm.getName() : hostname,
            spec != null && "windows".equalsIgnoreCase(spec.getOsFamily()),
            provider,
            entityEventQueue,
            objectMapper,
            customizationScheduler,
            exclusiveWork);
    if (install != null && install.answerFile() != null) {
      Duration left =
          GuestCustomizationMonitor.INSTALL_TIMEOUT.minus(
              Duration.between(vm.getCreatedAt(), Instant.now()));
      monitor.installing(left.isNegative() ? Duration.ofMinutes(1) : left);
    }
    monitor.start();
  }

  // ── VM Start ──────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmStartCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM start: vmId={}, externalVmIdSet={}, grantId={}, providerId={}",
          vmId,
          vm.getExternalId() != null && !vm.getExternalId().isBlank(),
          vm.getTenantDatacenterGrantId(),
          provider.id());
    }
    VmOperationRequest opRequest =
        VmOperationRequest.builder()
            .vmId(vmId)
            .externalVmId(vm.getExternalId())
            .correlationId(correlationId(entry))
            .build();
    VmOperationResult result = provider.startVm(opRequest).join();

    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(EntityEventTypes.VM_POWER_ON, vmId, entry.id(), Map.of());
      completeTask(entry);
    } else {
      publishEntityEvent(
          EntityEventTypes.VM_OPERATION_FAILED,
          vmId,
          entry.id(),
          Map.of("operation", "START", "message", startFailure(vmId, result)));
      failTask(entry, startFailure(vmId, result));
    }
  }

  /** The hypervisor does not say which device type it means when a USB device is unplugged. */
  private String startFailure(UUID vmId, VmOperationResult result) {
    String usb =
        placementStore.vmDevices(List.of(vmId)).stream()
            .filter(VmDevice::usb)
            .map(VmDevice::typeName)
            .distinct()
            .collect(Collectors.joining(", "));
    return usb.isEmpty()
        ? safeMessage(result)
        : safeMessage(result)
            + " The VM has USB devices ("
            + usb
            + "). It cannot start while one of them is not plugged into its server.";
  }

  // ── VM Stop ───────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmStopCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM stop: vmId={}, externalVmIdSet={}, grantId={}, providerId={}",
          vmId,
          vm.getExternalId() != null && !vm.getExternalId().isBlank(),
          vm.getTenantDatacenterGrantId(),
          provider.id());
    }
    VmOperationRequest opRequest =
        VmOperationRequest.builder()
            .vmId(vmId)
            .externalVmId(vm.getExternalId())
            .correlationId(correlationId(entry))
            .build();
    VmOperationResult result = provider.stopVm(opRequest).join();

    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(EntityEventTypes.VM_POWER_OFF, vmId, entry.id(), Map.of());
      completeTask(entry);
    } else {
      publishEntityEvent(
          EntityEventTypes.VM_OPERATION_FAILED,
          vmId,
          entry.id(),
          Map.of("operation", "STOP", "message", safeMessage(result)));
      failTask(entry, safeMessage(result));
    }
  }

  // ── VM Restart ────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmRestartCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM restart: vmId={}, externalVmIdSet={}, grantId={}, providerId={}",
          vmId,
          vm.getExternalId() != null && !vm.getExternalId().isBlank(),
          vm.getTenantDatacenterGrantId(),
          provider.id());
    }
    VmOperationRequest opRequest =
        VmOperationRequest.builder()
            .vmId(vmId)
            .externalVmId(vm.getExternalId())
            .correlationId(correlationId(entry))
            .build();
    VmOperationResult result = provider.restartVm(opRequest).join();

    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(
          EntityEventTypes.VM_POWER_ON, vmId, entry.id(), Map.of("restarted", "true"));
      completeTask(entry);
    } else {
      publishEntityEvent(
          EntityEventTypes.VM_OPERATION_FAILED,
          vmId,
          entry.id(),
          Map.of("operation", "RESTART", "message", safeMessage(result)));
      failTask(entry, safeMessage(result));
    }
  }

  // ── VM Suspend ────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmSuspendCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM suspend: vmId={}, externalVmIdSet={}, grantId={}, providerId={}",
          vmId,
          vm.getExternalId() != null && !vm.getExternalId().isBlank(),
          vm.getTenantDatacenterGrantId(),
          provider.id());
    }
    VmOperationRequest opRequest =
        VmOperationRequest.builder()
            .vmId(vmId)
            .externalVmId(vm.getExternalId())
            .correlationId(correlationId(entry))
            .build();
    VmOperationResult result = provider.suspendVm(opRequest).join();

    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(EntityEventTypes.VM_SUSPENDED, vmId, entry.id(), Map.of());
      completeTask(entry);
    } else {
      publishEntityEvent(
          EntityEventTypes.VM_OPERATION_FAILED,
          vmId,
          entry.id(),
          Map.of("operation", "SUSPEND", "message", safeMessage(result)));
      failTask(entry, safeMessage(result));
    }
  }

  // ── VM Resume ─────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmResumeCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM resume: vmId={}, externalVmIdSet={}, grantId={}, providerId={}",
          vmId,
          vm.getExternalId() != null && !vm.getExternalId().isBlank(),
          vm.getTenantDatacenterGrantId(),
          provider.id());
    }
    VmOperationRequest opRequest =
        VmOperationRequest.builder()
            .vmId(vmId)
            .externalVmId(vm.getExternalId())
            .correlationId(correlationId(entry))
            .build();
    VmOperationResult result = provider.resumeVm(opRequest).join();

    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(EntityEventTypes.VM_POWER_ON, vmId, entry.id(), Map.of("resumed", "true"));
      completeTask(entry);
    } else {
      publishEntityEvent(
          EntityEventTypes.VM_OPERATION_FAILED,
          vmId,
          entry.id(),
          Map.of("operation", "RESUME", "message", safeMessage(result)));
      failTask(entry, safeMessage(result));
    }
  }

  // ── VM Delete ─────────────────────────────────────────────────────────────

  @Transactional
  protected void processVmDeleteCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;
    // Two deletes can be queued together. The hypervisor may have given the VM's ID to another VM
    // since the first one, so it must not be asked again.
    if (vm.getStatus() == VmStatus.DELETED) {
      log.info("VM {} is already deleted", vmId);
      completeTask(entry);
      return;
    }

    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElse(null);
    String failure = "No provider available";
    if (provider != null) {
      if (log.isDebugEnabled()) {
        log.debug(
            "VM delete: vmId={}, externalVmIdSet={}, grantId={}, providerId={}",
            vmId,
            vm.getExternalId() != null && !vm.getExternalId().isBlank(),
            vm.getTenantDatacenterGrantId(),
            provider.id());
      }
      VmDeletionRequest delRequest =
          VmDeletionRequest.builder().vmId(vmId).correlationId(correlationId(entry)).build();
      try {
        VmDeletionResult result = provider.deleteVm(delRequest).join();
        if (result.resultType() == VmDeletionResult.ResultType.SUCCESS) {
          failure = null;
        } else {
          failure = result.message() != null ? result.message() : "VM deletion failed";
        }
      } catch (RuntimeException e) {
        Interruptions.rethrow(e);
        failure = e.getMessage() != null ? e.getMessage() : "VM deletion failed";
      }
    }

    // A VM whose build failed has nothing on the hypervisor to remove, so only its record is left.
    if (failure != null && !neverBuilt(vm)) {
      if (provider != null) {
        publishEntityEvent(
            EntityEventTypes.VM_DELETION_FAILED,
            vmId,
            entry.id(),
            Map.of("error_code", "PROVIDER_ERROR", "message", failure));
      }
      failTask(entry, failure);
      return;
    }
    if (failure != null) {
      log.info("Deleting VM {} that was never built (provider said: {})", vmId, failure);
    }
    publishEntityEvent(EntityEventTypes.VM_DELETED, vmId, entry.id(), Map.of());
    completeTask(entry);
  }

  /** Whether the VM never got onto a hypervisor, and no job is still putting it there. */
  private boolean neverBuilt(VmEntity vm) {
    if (vm.getExternalId() != null && !vm.getExternalId().isBlank()) return false;
    return jobRepository
        .findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
            List.of(vm.getId()), List.of(JobStatus.PENDING, JobStatus.RUNNING))
        .stream()
        .noneMatch(
            job -> job.getJobType() == JobType.VM_CREATE || job.getJobType() == JobType.VM_RESTORE);
  }

  // ── VM Move ───────────────────────────────────────────────────────────────

  protected void processMoveCommand(CommandMessage entry) {
    VmEntity vm = requireVm(entry.entityId(), entry);
    if (vm == null) return;
    VmMoveCommands.Outcome outcome = moveCommands.run(entry, vm);
    if (outcome.event() != null) {
      publishEntityEvent(EntityEventTypes.VM_MOVE_ENDED, vm.getId(), entry.id(), outcome.event());
    }
    switch (outcome.ending()) {
      case DONE -> completeTask(entry);
      case FAILED -> failTask(entry, outcome.error());
      case CANCELLED ->
          settle(
              entry,
              () -> commandQueue.markCompleted(entry),
              TaskEventTypes.CANCELLED,
              buildTaskPayload(entry, Map.of()));
      default -> throw new IllegalStateException("Unknown ending " + outcome.ending());
    }
  }

  // ── Attach / Detach ISO ───────────────────────────────────────────────────

  @Transactional
  protected void processVmAttachIsoCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    Object rawIsoId = entry.payload() != null ? entry.payload().get("isoContentItemId") : null;
    if (rawIsoId == null) {
      failTask(entry, "Missing isoContentItemId");
      return;
    }
    ContentItemEntity isoItem =
        contentItemRepository.findById(UUID.fromString(rawIsoId.toString())).orElse(null);
    if (isoItem == null) {
      failTask(entry, "ISO content item not found");
      return;
    }
    try {
      ContentItemResolution.assertAvailableIso(isoItem);
    } catch (Exception e) {
      failTask(entry, e.getMessage());
      return;
    }

    Optional<ProviderContext> contextOpt =
        providerRegistry.createContextForTenantDatacenter(vm.getTenantDatacenterGrantId());
    if (contextOpt.isEmpty()) {
      failTask(entry, "Failed to create provider context");
      return;
    }
    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    IsoAttachment att = ContentItemResolution.toIsoAttachment(isoItem);
    if (log.isDebugEnabled()) {
      log.debug(
          "VM attachIso: vmId={}, isoContentItemId={}, isoPath={}, deviceName={}, bootable={}, "
              + "providerId={}, providerContextSummary={}",
          vmId,
          isoItem.getId(),
          att.isoPath(),
          att.deviceName(),
          att.bootable(),
          provider.id(),
          summarizeProviderContext(contextOpt.get()));
    }
    VmIsoAttachProviderRequest req =
        new VmIsoAttachProviderRequest(
            vmId,
            vm.getExternalId(),
            att.isoPath(),
            att.deviceName(),
            att.bootable(),
            contextOpt.get(),
            correlationId(entry));
    VmOperationResult result = provider.attachIso(req).join();
    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(
          EntityEventTypes.VM_ISO_ATTACHED,
          vmId,
          entry.id(),
          Map.of("iso_content_item_id", isoItem.getId().toString()));
      completeTask(entry);
    } else {
      failTask(entry, result.message() != null ? result.message() : "attachIso failed");
    }
  }

  @Transactional
  protected void processVmDetachIsoCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    Object rawDevice = entry.payload() != null ? entry.payload().get("deviceName") : null;
    if (rawDevice == null || rawDevice.toString().isBlank()) {
      failTask(entry, "Missing deviceName");
      return;
    }

    Optional<ProviderContext> contextOpt =
        providerRegistry.createContextForTenantDatacenter(vm.getTenantDatacenterGrantId());
    if (contextOpt.isEmpty()) {
      failTask(entry, "Failed to create provider context");
      return;
    }
    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM detachIso: vmId={}, deviceName={}, providerId={}, providerContextSummary={}",
          vmId,
          rawDevice,
          provider.id(),
          summarizeProviderContext(contextOpt.get()));
    }
    VmIsoDetachProviderRequest req =
        new VmIsoDetachProviderRequest(
            vmId, vm.getExternalId(), rawDevice.toString(), contextOpt.get(), correlationId(entry));
    VmOperationResult result = provider.detachIso(req).join();
    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      publishEntityEvent(
          EntityEventTypes.VM_ISO_DETACHED,
          vmId,
          entry.id(),
          Map.of("device_name", rawDevice.toString()));
      completeTask(entry);
    } else {
      failTask(entry, result.message() != null ? result.message() : "detachIso failed");
    }
  }

  // ── Add / remove disks and network cards ──────────────────────────────────

  /**
   * Carries out one change of a disk, a network card or a device of the server. Every failure is
   * reported as an entity event too, so that core-services settles the entry.
   */
  @Transactional
  protected void processVmDeviceChangeCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    Map<String, Object> payload = entry.payload() == null ? Map.of() : entry.payload();
    String kind = String.valueOf(payload.get("deviceKind"));
    String action = String.valueOf(payload.get("action"));
    Object slot = payload.get("slot");
    Map<String, Object> change = new HashMap<>();
    change.put("device_kind", kind);
    change.put("action", action);
    change.put("slot", String.valueOf(slot));
    String error;
    try {
      int number = Integer.parseInt(String.valueOf(slot));
      error =
          "device".equals(kind)
              ? changePassthrough(vm, "add".equals(action), number, change)
              : changeDevice(vm, kind, action, number);
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      log.warn("VM {} {} {} failed: {}", vmId, action, kind, e.getMessage(), e);
      error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
    if (error == null) {
      publishEntityEvent(EntityEventTypes.VM_DEVICE_CHANGED, vmId, entry.id(), change);
      completeTask(entry);
    } else {
      publishEntityEvent(EntityEventTypes.VM_DEVICE_CHANGE_FAILED, vmId, entry.id(), change);
      failTask(entry, error);
    }
  }

  /**
   * Returns null when the device was added or removed, and otherwise why it was not.
   *
   * @param change gets the number of an added device on the hypervisor
   */
  private String changePassthrough(
      VmEntity vm, boolean adding, int slot, Map<String, Object> change) {
    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElseThrow(() -> new IllegalStateException("No provider available for datacenter"));
    VmDevice device =
        placementStore.vmDevices(List.of(vm.getId())).stream()
            .filter(found -> found.slot() == slot)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("The VM has no device in slot " + slot));
    VmDeviceRequest request =
        new VmDeviceRequest(vm.getId(), vm.getExternalId(), device.attached());
    if (!adding) {
      return failureOf(provider.removeDevice(request).join());
    }
    VmOperationResult result = provider.addDevice(request).join();
    String failure = failureOf(result);
    if (failure == null
        && result.vmInfo() != null
        && result.vmInfo().metadata() != null
        && result.vmInfo().metadata().get(VmDeviceRequest.NUMBER) != null) {
      change.put("number", result.vmInfo().metadata().get(VmDeviceRequest.NUMBER).toString());
    }
    return failure;
  }

  /** Returns null when the change was made, and otherwise why it was not. */
  private String changeDevice(VmEntity vm, String kind, String action, int slot) {
    ProviderContext context =
        providerRegistry
            .createContextForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElseThrow(() -> new IllegalStateException("Failed to create provider context"));
    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElseThrow(() -> new IllegalStateException("No provider available for datacenter"));
    boolean adding = "add".equals(action);
    JsonNode spec = readSpec(vm.getSpec());
    JsonNode devices =
        "disk".equals(kind)
            ? spec.path("storage").path("disks")
            : spec.path("network").path("nics");
    int position = 0;
    while (position < devices.size() && devices.get(position).path("slot").asInt(-1) != slot) {
      position++;
    }
    if (position == devices.size()) {
      throw new IllegalStateException("The VM's spec has no " + kind + " in slot " + slot);
    }
    JsonNode device = devices.get(position);

    if ("disk".equals(kind)) {
      String storage =
          adding
              ? DiskStorageNames.resolve(spec, provider.id(), storageOverrideRepository)
                  .get(position)
              : "";
      VmDiskChangeRequest request =
          new VmDiskChangeRequest(
              vm.getId(),
              vm.getExternalId(),
              slot,
              device.path("sizeMb").asLong(0),
              storage.isBlank() ? null : storage);
      return failureOf(
          adding ? provider.addDisk(request).join() : provider.removeDisk(request).join());
    }

    String macAddress = device.path("macAddress").asString("");
    ResolvedNicAttachment attachment = null;
    List<UUID> groups = List.of();
    if (adding) {
      VmNicPlanner.NicIntent intent =
          VmNicPlanner.readIntents(spec, vm.getSubnetId()).get(position);
      groups = intent.securityGroupIds();
      attachment = resolveAddedNic(vm, intent, macAddress);
    }
    VmNicChangeRequest request =
        new VmNicChangeRequest(
            vm.getId(),
            vm.getExternalId(),
            slot,
            position,
            devices.size(),
            macAddress.isBlank() ? null : macAddress,
            attachment);
    if (!adding) {
      return failureOf(provider.removeNic(request).join());
    }
    VmOperationResult result = provider.addNic(request).join();
    if (failureOf(result) == null && !groups.isEmpty()) {
      try {
        applyNicPolicy(context, vm, result, slot, attachment);
      } catch (RuntimeException e) {
        // A card without its security groups would be open.
        provider.removeNic(request).join();
        throw e;
      }
    }
    return failureOf(result);
  }

  private ResolvedNicAttachment resolveAddedNic(
      VmEntity vm, VmNicPlanner.NicIntent intent, String macAddress) {
    String node = nodeName(vm);
    if (node != null) {
      VmNicPlanner.requireCompatibleNode(node, eligibleNodes(intent.subnetId()));
    }
    ResolvedNicAttachment nic =
        VmNicPlanner.withPolicies(resolveSubnetNic(intent.subnetId()), intent.securityGroupIds());
    return new ResolvedNicAttachment(
        nic.attachmentType(),
        nic.networkName(),
        nic.bridgeName(),
        nic.vlanTag(),
        nic.model(),
        macAddress.isBlank() ? nic.macAddress() : macAddress,
        // Proxmox filters a card only with its firewall flag set.
        nic.firewallEnabled() || !intent.securityGroupIds().isEmpty(),
        nic.rateLimitMbps(),
        nic.mtu(),
        nic.providerMetadata());
  }

  private String nodeName(VmEntity vm) {
    if (nodeRepository == null || vm.getNodeId() == null) {
      return null;
    }
    return nodeRepository.findById(vm.getNodeId()).map(n -> n.getName()).orElse(null);
  }

  private void applyNicPolicy(
      ProviderContext context,
      VmEntity vm,
      VmOperationResult added,
      int slot,
      ResolvedNicAttachment nic) {
    Object node =
        added.vmInfo() == null || added.vmInfo().metadata() == null
            ? nodeName(vm)
            : added.vmInfo().metadata().get("node");
    applyFirewall(
        context, node == null ? null : node.toString(), vm.getExternalId(), "net" + slot, nic);
  }

  private static String failureOf(VmOperationResult result) {
    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      return null;
    }
    if (result.message() != null) {
      return result.message();
    }
    return result.error() != null ? result.error().message() : "The provider refused the change";
  }

  // ── Publish VM Template ───────────────────────────────────────────────────

  @Transactional
  protected void processVmPublishTemplateCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmEntity vm = requireVm(vmId, entry);
    if (vm == null) return;

    Object rawCi = entry.payload() != null ? entry.payload().get("contentItemId") : null;
    if (rawCi == null) {
      failTask(entry, "Missing contentItemId");
      return;
    }
    ContentItemEntity item =
        contentItemRepository.findById(UUID.fromString(rawCi.toString())).orElse(null);
    if (item == null) {
      failTask(entry, "Content item not found");
      return;
    }
    if (item.getProviderRelativePath() == null || item.getProviderRelativePath().isBlank()) {
      failTask(entry, "Content item has no provider path");
      return;
    }

    Optional<ProviderContext> contextOpt =
        providerRegistry.createContextForTenantDatacenter(vm.getTenantDatacenterGrantId());
    if (contextOpt.isEmpty()) {
      failTask(entry, "Failed to create provider context");
      return;
    }
    VmProvider provider = resolveProvider(vm, entry);
    if (provider == null) return;

    if (log.isDebugEnabled()) {
      log.debug(
          "VM publishTemplate: vmId={}, contentItemId={}, templateRelPath={}, targetName={}, "
              + "providerId={}, providerContextSummary={}",
          vmId,
          item.getId(),
          item.getProviderRelativePath(),
          item.getName(),
          provider.id(),
          summarizeProviderContext(contextOpt.get()));
    }
    VmTemplateExportRequest exportReq =
        new VmTemplateExportRequest(
            vm.getExternalId(),
            item.getProviderRelativePath(),
            item.getName(),
            contextOpt.get(),
            correlationId(entry));
    VmTemplateExportResult result = provider.cloneVmAsTemplate(exportReq).join();

    if (result.resultType() == VmTemplateExportResult.ResultType.SUCCESS) {
      // Content item status update — still via direct write (content entity events are a future
      // iteration).
      item.setContentStatus("available");
      if (result.sizeBytes() != null) item.setSizeBytes(result.sizeBytes());
      contentItemRepository.save(item);
      completeTask(entry);
    } else {
      item.setContentStatus("failed");
      contentItemRepository.save(item);
      String msg =
          result.error() != null && result.error().message() != null
              ? result.error().message()
              : "Template export failed";
      failTask(entry, msg);
    }
  }

  // ── Resize ────────────────────────────────────────────────────────────────

  /**
   * Always publishes {@code vm.resized}, with whatever was applied, so that core-services records
   * it and releases the reservation.
   */
  @Transactional
  protected void processVmResizeCommand(CommandMessage entry) {
    UUID vmId = entry.entityId();
    VmResizeResult result;
    try {
      VmEntity vm = vmRepository.findById(vmId).orElse(null);
      VmProvider provider =
          vm == null
              ? null
              : providerRegistry
                  .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
                  .orElse(null);
      if (provider == null) {
        result = VmResizeResult.failure(vm == null ? "VM not found" : "No provider available");
      } else {
        result = provider.resizeVm(resizeRequest(entry, vm)).join();
      }
    } catch (Exception e) {
      Interruptions.rethrow(e);
      log.error("Resize of VM {} failed: {}", vmId, e.getMessage(), e);
      result = VmResizeResult.failure(String.valueOf(e.getMessage()));
    }

    Map<String, Object> applied = new HashMap<>();
    if (result.cpus() != null) applied.put("cpus", result.cpus());
    if (result.memoryMb() != null) applied.put("memory_mb", result.memoryMb());
    Map<String, Long> disks = new HashMap<>();
    result.diskSizesMb().forEach((slot, size) -> disks.put(slot.toString(), size));
    applied.put("disk_sizes_mb", disks);
    publishEntityEvent(EntityEventTypes.VM_RESIZED, vmId, entry.id(), applied);

    if (result.succeeded()) {
      completeTask(entry);
    } else {
      failTask(entry, result.errorMessage());
    }
  }

  private VmResizeRequest resizeRequest(CommandMessage entry, VmEntity vm) {
    Map<String, Object> payload = entry.payload();
    Map<Integer, Long> disks = new java.util.TreeMap<>();
    if (payload.get("diskSizesMb") instanceof Map<?, ?> sizes) {
      sizes.forEach(
          (slot, size) ->
              disks.put(Integer.parseInt(slot.toString()), Long.parseLong(size.toString())));
    }
    return new VmResizeRequest(
        vm.getId(),
        vm.getExternalId(),
        intValue(payload.get("cpus")),
        intValue(payload.get("memoryMb")),
        disks,
        correlationId(entry));
  }

  private static Integer intValue(Object value) {
    return value == null ? null : Integer.valueOf(value.toString());
  }

  // ── Snapshots ─────────────────────────────────────────────────────────────

  private enum SnapshotAction {
    CREATE(EntityEventTypes.VM_SNAPSHOT_CREATED, EntityEventTypes.VM_SNAPSHOT_CREATE_FAILED),
    DELETE(EntityEventTypes.VM_SNAPSHOT_DELETED, EntityEventTypes.VM_SNAPSHOT_DELETE_FAILED),
    REVERT(EntityEventTypes.VM_SNAPSHOT_REVERTED, EntityEventTypes.VM_SNAPSHOT_REVERT_FAILED);

    private final String done;
    private final String failed;

    SnapshotAction(String done, String failed) {
      this.done = done;
      this.failed = failed;
    }
  }

  @Transactional
  protected void processSnapshotCommand(CommandMessage entry, SnapshotAction action) {
    UUID vmId = entry.entityId();
    UUID snapshotId = UUID.fromString(entry.payload().get("snapshotId").toString());
    VmOperationResult result;
    try {
      result = runSnapshotAction(entry, action, snapshotId);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      log.error("Snapshot {} of VM {} failed: {}", action, vmId, e.getMessage(), e);
      result = VmOperationResult.failure(String.valueOf(e.getMessage()));
    }

    Map<String, Object> payload = new HashMap<>();
    payload.put("snapshot_id", snapshotId.toString());
    if (result.resultType() == VmOperationResult.ResultType.SUCCESS) {
      if (result.vmInfo() != null && result.vmInfo().powerState() != null) {
        payload.put("power_state", result.vmInfo().powerState().name());
      }
      publishEntityEvent(action.done, vmId, entry.id(), payload);
      completeTask(entry);
    } else {
      publishEntityEvent(action.failed, vmId, entry.id(), payload);
      failTask(entry, safeMessage(result));
    }
  }

  private VmOperationResult runSnapshotAction(
      CommandMessage entry, SnapshotAction action, UUID snapshotId) {
    VmEntity vm = vmRepository.findById(entry.entityId()).orElse(null);
    if (vm == null) {
      return VmOperationResult.failure("VM not found");
    }
    VmSnapshotEntity snapshot = vmSnapshotRepository.findById(snapshotId).orElse(null);
    if (snapshot == null) {
      return VmOperationResult.failure("Snapshot not found");
    }
    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElse(null);
    if (provider == null) {
      return VmOperationResult.failure("No provider available");
    }
    VmSnapshotRequest request =
        new VmSnapshotRequest(
            vm.getId(),
            vm.getExternalId(),
            VmSnapshotRequest.hypervisorName(snapshot.getId()),
            snapshot.getName(),
            snapshot.isIncludeMemory(),
            correlationId(entry));
    return switch (action) {
      case CREATE -> provider.createSnapshot(request).join();
      case DELETE -> provider.deleteSnapshot(request).join();
      case REVERT -> provider.revertSnapshot(request).join();
    };
  }

  // ── Backups ───────────────────────────────────────────────────────────────

  @Transactional
  protected void processBackupCommand(CommandMessage entry) {
    VmEntity vm = requireVm(entry.entityId(), entry);
    if (vm == null) return;
    VmBackupCommands.Outcome outcome = backupCommands.run(entry, vm, backupNetworks);
    outcome
        .events()
        .forEach(
            event -> publishEntityEvent(event.type(), vm.getId(), entry.id(), event.payload()));
    if (outcome.error() == null) {
      completeTask(entry);
    } else {
      failTask(entry, outcome.error());
    }
  }

  private final VmBackupCommands.Networks backupNetworks =
      new VmBackupCommands.Networks() {
        @Override
        public List<ResolvedNicAttachment> resolve(
            JsonNode spec, UUID subnetId, ProviderContext context) {
          List<VmNicPlanner.NicIntent> intents = VmNicPlanner.readIntents(spec, subnetId);
          return intents.isEmpty()
              ? List.of()
              : VmNicPlanner.resolveAll(
                  intents,
                  selectedNode(context),
                  VmTaskExecutor.this::eligibleNodes,
                  VmTaskExecutor.this::resolveSubnetNic);
        }

        @Override
        public void protect(
            ProviderContext context, RestoredVm vm, List<ResolvedNicAttachment> nics) {
          for (int i = 0; i < nics.size(); i++) {
            applyFirewall(context, vm.node(), String.valueOf(vm.vmid()), "net" + i, nics.get(i));
          }
        }

        @Override
        public String nodeOf(ProviderContext context) {
          return selectedNode(context);
        }

        @Override
        public UUID nodeId(ProviderContext context, String node) {
          return placedNodeId(context, node);
        }
      };

  // ── Console Resolve (special: writes result back into command payload) ────

  @Transactional
  protected void processVmConsoleResolveCommand(CommandMessage entry) {
    Map<String, Object> payload = entry.payload();
    if (payload == null || payload.isEmpty()) {
      failTask(entry, "Missing console payload");
      return;
    }

    Object grantObj = payload.get(VmConsoleResolvePayloadKeys.TENANT_DATACENTER_GRANT_ID);
    if (grantObj == null) {
      failTask(entry, "Missing tenantDatacenterGrantId");
      return;
    }
    UUID grantId;
    try {
      grantId = UUID.fromString(grantObj.toString());
    } catch (IllegalArgumentException e) {
      failTask(entry, "Invalid tenantDatacenterGrantId");
      return;
    }

    UUID vmId = entry.entityId();
    String externalId =
        Optional.ofNullable(payload.get(VmConsoleResolvePayloadKeys.EXTERNAL_ID))
            .map(Object::toString)
            .orElse("");
    UUID nodeId = null;
    Object rawNode = payload.get(VmConsoleResolvePayloadKeys.NODE_ID);
    if (rawNode != null && !rawNode.toString().isBlank()) {
      try {
        nodeId = UUID.fromString(rawNode.toString());
      } catch (IllegalArgumentException e) {
        failTask(entry, "Invalid nodeId");
        return;
      }
    }

    Object rawProviderId = payload.get(VmConsoleResolvePayloadKeys.PROVIDER_ID);
    String providerIdStr =
        rawProviderId != null && !rawProviderId.toString().isBlank()
            ? rawProviderId.toString()
            : null;
    VmProvider provider = null;
    if (providerIdStr != null) {
      provider = providerRegistry.getProviderById(providerIdStr).orElse(null);
    }
    if (provider == null) {
      provider = providerRegistry.resolveProviderForTenantDatacenter(grantId).orElse(null);
    }
    if (provider == null) {
      failTask(entry, "No provider for this VM");
      return;
    }

    if (log.isDebugEnabled()) {
      log.debug(
          "VM console resolve: vmId={}, grantId={}, externalIdSet={}, nodeIdSet={}, "
              + "payloadProviderId={}, vmProviderBeanId={}",
          vmId,
          grantId,
          externalId != null && !externalId.isBlank(),
          nodeId != null,
          providerIdStr,
          provider.id());
    }

    VmConsoleConnectionInfo info;
    try {
      info =
          provider
              .getConsoleConnection(new VmConsoleRequest(vmId, grantId, externalId, nodeId))
              .join();
    } catch (Exception e) {
      Throwable c = e.getCause() != null ? e.getCause() : e;
      log.warn(
          "VM console resolve failed: commandId={}, vmId={}, message={}",
          entry.id(),
          vmId,
          c.getMessage());
      failTask(entry, c.getMessage() != null ? c.getMessage() : "Provider error");
      return;
    }

    // Single commit for payload + COMPLETED so API pollers never see COMPLETED with a stale
    // payload.
    Map<String, Object> result = new HashMap<>(payload);
    result.put(VmConsoleResolvePayloadKeys.RESOLVED, true);
    result.put(VmConsoleResolvePayloadKeys.CONSOLE_TYPE, info.consoleType().name());
    result.put(VmConsoleResolvePayloadKeys.HOST, info.host());
    result.put(VmConsoleResolvePayloadKeys.PORT, info.port());
    result.put(VmConsoleResolvePayloadKeys.TLS, info.tls());
    if (info.password() != null) {
      result.put(VmConsoleResolvePayloadKeys.PASSWORD, info.password());
    }
    if (info.upstreamWebSocketUrl() != null && !info.upstreamWebSocketUrl().isBlank()) {
      result.put(VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_URL, info.upstreamWebSocketUrl());
    }
    if (info.upstreamWebSocketCookie() != null && !info.upstreamWebSocketCookie().isBlank()) {
      result.put(
          VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_COOKIE, info.upstreamWebSocketCookie());
    }
    if (info.upstreamWebSocketCsrfToken() != null && !info.upstreamWebSocketCsrfToken().isBlank()) {
      result.put(
          VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_CSRF, info.upstreamWebSocketCsrfToken());
    }
    if (info.upstreamWebSocketAuthorization() != null
        && !info.upstreamWebSocketAuthorization().isBlank()) {
      result.put(
          VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_AUTHORIZATION,
          info.upstreamWebSocketAuthorization());
    }

    commandQueue.completeWithPayload(entry, result);
    log.info(
        "VM console resolve succeeded: commandId={}, vmId={}, consoleType={}, host={}, port={}, tls={}",
        entry.id(),
        vmId,
        info.consoleType(),
        info.host(),
        info.port(),
        info.tls());
    // No task event for console resolve — it is a synchronous polling flow handled in VmsService.
  }

  // ── Task lifecycle helpers ─────────────────────────────────────────────────

  private void publishTaskStarted(CommandMessage entry) {
    transactions.executeWithoutResult(
        tx -> {
          commandQueue.requireClaim(entry);
          taskEventQueue.publishTaskEvent(
              entry.id(), TaskEventTypes.STARTED, buildTaskPayload(entry, Map.of()));
        });
  }

  private void completeTask(CommandMessage entry) {
    settle(
        entry,
        () -> commandQueue.markCompleted(entry),
        TaskEventTypes.COMPLETED,
        buildTaskPayload(entry, Map.of()));
  }

  private void failTask(CommandMessage entry, String error) {
    String errorMessage = error;
    if (error != null && BACKUP_LOCK.matcher(error).find()) {
      // Proxmox refused it before anything changed, so the VM is what it was.
      errorMessage = BACKUP_RUNS;
      unreported
          .getOrDefault(entry.id(), new ArrayList<>())
          .removeIf(event -> CHANGE_FAILED.contains(event.type()));
    }
    String message = errorMessage;
    settle(
        entry,
        () -> commandQueue.markFailed(entry, message),
        TaskEventTypes.FAILED,
        buildTaskPayload(entry, Map.of("errorMessage", message != null ? message : "unknown")));
  }

  /**
   * Ends the command and stores everything there is to report about it, or nothing. When that is
   * not possible the command is left for the next attempt: failing it would hide what was done.
   */
  private void settle(
      CommandMessage entry, Runnable end, String taskEvent, Map<String, Object> taskPayload) {
    List<VmEvent> events = unreported.getOrDefault(entry.id(), List.of());
    try {
      transactions.executeWithoutResult(
          tx -> {
            end.run();
            for (VmEvent event : events) {
              entityEventQueue.publishEntityEvent(
                  EntityType.VM, event.vmId(), event.type(), entry.id(), event.payload());
            }
            taskEventQueue.publishTaskEvent(entry.id(), taskEvent, taskPayload);
          });
    } catch (CommandInterruptedException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new CommandInterruptedException("The result could not be stored", e);
    }
    unreported.remove(entry.id());
  }

  private void resolveScripts(VmCustomizationSpec spec) throws Exception {
    ScriptFetcher fetcher = new ScriptFetcher(Path.of(contentStoragePath));

    if (spec.getLinux() != null) {
      LinuxCustomizationSpec linux = spec.getLinux();
      List<UUID> preIds = extractUuids(linux, "preScriptItemIds");
      List<UUID> postIds = extractUuids(linux, "postScriptItemIds");
      if (!preIds.isEmpty()) {
        linux.setResolvedPreScripts(fetchScriptsByIds(fetcher, preIds));
      }
      if (!postIds.isEmpty()) {
        linux.setResolvedPostScripts(fetchScriptsByIds(fetcher, postIds));
      }
    }

    if (spec.getWindows() != null) {
      WindowsCustomizationSpec windows = spec.getWindows();
      List<UUID> preIds = extractUuids(windows, "preScriptItemIds");
      List<UUID> postIds = extractUuids(windows, "postScriptItemIds");
      if (!preIds.isEmpty()) {
        windows.setResolvedPreScripts(fetchScriptsByIds(fetcher, preIds));
      }
      if (!postIds.isEmpty()) {
        windows.setResolvedPostScripts(fetchScriptsByIds(fetcher, postIds));
      }
    }
  }

  @SuppressWarnings("unchecked")
  private List<UUID> extractUuids(Object obj, String fieldName) {
    try {
      var field = obj.getClass().getDeclaredField(fieldName);
      field.setAccessible(true);
      Object val = field.get(obj);
      if (val instanceof List<?> list) {
        return list.stream()
            .filter(Objects::nonNull)
            .map(o -> UUID.fromString(o.toString()))
            .toList();
      }
    } catch (Exception ignored) {
    }
    return List.of();
  }

  private List<String> fetchScriptsByIds(ScriptFetcher fetcher, List<UUID> ids) throws Exception {
    List<ScriptFetcher.ScriptRef> refs = new ArrayList<>();
    for (UUID id : ids) {
      ContentItemEntity item =
          contentItemRepository
              .findById(id)
              .orElseThrow(() -> new IllegalStateException("Script content item not found: " + id));
      ContentItemResolution.assertAvailableScript(item);
      refs.add(new ScriptFetcher.ScriptRef(id, item.getProviderRelativePath(), item.getChecksum()));
    }
    return fetcher.fetchScripts(refs);
  }

  /** Holds the event back until the command ends, see {@link #settle}. */
  private void publishEntityEvent(
      String eventType, UUID entityId, UUID taskId, Map<String, Object> payload) {
    unreported
        .computeIfAbsent(taskId, id -> new ArrayList<>())
        .add(new VmEvent(eventType, entityId, payload));
  }

  private Map<String, Object> buildTaskPayload(CommandMessage entry, Map<String, Object> extra) {
    Map<String, Object> p = new HashMap<>(extra);
    Object jobId = entry.payload() != null ? entry.payload().get("jobId") : null;
    if (jobId != null) p.put("jobId", jobId);
    return p;
  }

  // ── Entity / provider resolution helpers ──────────────────────────────────

  private VmEntity requireVm(UUID vmId, CommandMessage entry) {
    VmEntity vm = vmRepository.findById(vmId).orElse(null);
    if (vm == null) {
      failTask(entry, "VM not found: " + vmId);
    }
    return vm;
  }

  private VmProvider resolveProvider(VmEntity vm, CommandMessage entry) {
    VmProvider provider =
        providerRegistry
            .resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId())
            .orElse(null);
    if (provider == null) {
      failTask(entry, "No provider available");
    }
    return provider;
  }

  private String correlationId(CommandMessage entry) {
    if (entry.metadata() != null && entry.metadata().get("requestId") != null) {
      return entry.metadata().get("requestId");
    }
    return entry.correlationId() != null ? entry.correlationId() : entry.id().toString();
  }

  private String safeMessage(VmOperationResult result) {
    return result.message() != null ? result.message() : "Operation failed";
  }

  /** Placement + metadata only (no credentials). */
  private static String summarizeProviderContext(ProviderContext ctx) {
    if (ctx == null) {
      return "null";
    }
    StringBuilder sb = new StringBuilder();
    sb.append("type=").append(ctx.getProviderType());
    ctx.getPlacementInfo()
        .ifPresent(
            p -> {
              if (p.preferences() != null && !p.preferences().isEmpty()) {
                sb.append(", preferences=").append(p.preferences());
              }
            });
    Map<String, Object> meta = ctx.getMetadata();
    if (meta != null && !meta.isEmpty()) {
      sb.append(", meta=").append(meta);
    }
    return sb.toString();
  }

  private void enforceFirewall(
      ProviderContext context, VmCreationResult result, List<ResolvedNicAttachment> nics) {
    if (nics == null || nics.isEmpty()) {
      return;
    }
    for (int i = 0; i < nics.size(); i++) {
      applyFirewall(context, selectedNode(context), result.externalVmId(), "net" + i, nics.get(i));
    }
  }

  private void applyFirewall(
      ProviderContext context,
      String node,
      String externalVmId,
      String iface,
      ResolvedNicAttachment nic) {
    List<UUID> groups = VmNicPlanner.payloads(List.of(nic)).get(0).securityGroupIds();
    if (groups.isEmpty()) {
      return;
    }
    if (node == null || externalVmId == null || externalVmId.isBlank()) {
      throw new IllegalStateException(
          "firewall policy requires the selected node and Proxmox VM id");
    }
    long vmid = Long.parseLong(externalVmId);
    if (context.getConnectionInfo() == null || securityGroupRuleRepository == null) {
      throw new IllegalStateException("firewall policy cannot be loaded for VM " + vmid);
    }
    ProxmoxSecurityGroupApplier applier =
        new ProxmoxSecurityGroupApplier(
            new ProxmoxFirewallAdmin(
                new ProxmoxApiClient(
                    context.getConnectionInfo().endpoint(),
                    context.getConnectionInfo().credentials())));
    String device = ProxmoxNicRenderer.render(nic);
    for (UUID groupId : groups) {
      List<RuleIntent> intents = loadRuleIntents(groupId);
      Policy policy =
          ProxmoxSecurityGroupTranslator.translate(groupId, intents, knownAddresses(intents));
      applier.applyNic(node, vmid, iface, device, policy);
    }
  }

  private List<RuleIntent> loadRuleIntents(UUID securityGroupId) {
    List<RuleIntent> intents = new java.util.ArrayList<>();
    for (SecurityGroupRuleEntity rule :
        securityGroupRuleRepository.findBySecurityGroupId(securityGroupId)) {
      UUID peer =
          rule.getSourceSecurityGroup() == null ? null : rule.getSourceSecurityGroup().getId();
      intents.add(
          new RuleIntent(
              rule.getDirection() == null ? null : rule.getDirection().name(),
              rule.getProtocol() == null ? "ALL" : rule.getProtocol().name(),
              rule.getPortRangeMin(),
              rule.getPortRangeMax(),
              rule.getCidr(),
              peer));
    }
    return intents;
  }

  private java.util.Map<UUID, List<String>> knownAddresses(List<RuleIntent> intents) {
    java.util.Map<UUID, List<String>> known = new java.util.LinkedHashMap<>();
    for (RuleIntent intent : intents) {
      UUID peer = intent.sourceSecurityGroupId();
      if (peer == null || known.containsKey(peer)) {
        continue;
      }
      List<String> addresses =
          securityGroupAddressSource == null
              ? List.of()
              : securityGroupAddressSource.knownAddresses(peer);
      known.put(peer, addresses == null ? List.of() : addresses);
    }
    return known;
  }

  private JsonNode readSpec(String specJson) {
    if (specJson == null || specJson.isBlank() || objectMapper == null) {
      return null;
    }
    try {
      return objectMapper.readTree(specJson);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("VM spec JSON is not usable: " + e.getMessage(), e);
    }
  }

  /** The Muxon node matching the hypervisor node the provider reports, or null. */
  private UUID placedNodeId(ProviderContext context, VmCreationResult result) {
    Object node =
        result.vmInfo() == null || result.vmInfo().metadata() == null
            ? null
            : result.vmInfo().metadata().get("node");
    return placedNodeId(context, node == null ? null : node.toString());
  }

  private UUID placedNodeId(ProviderContext context, String node) {
    Map<String, Object> meta = context.getMetadata();
    Object providerId = meta == null ? null : meta.get("providerId");
    if (nodeRepository == null || providerId == null || node == null) {
      return null;
    }
    return nodeRepository
        .findByProvider_IdAndExternalId(UUID.fromString(providerId.toString()), node)
        .map(n -> n.getId())
        .orElse(null);
  }

  private static String selectedNode(ProviderContext context) {
    if (context.getMetadata() != null && context.getMetadata().get("targetNode") != null) {
      return context.getMetadata().get("targetNode").toString();
    }
    return context
        .getPlacementInfo()
        .map(info -> info.preferences() == null ? null : info.preferences().get("nodeName"))
        .orElse(null);
  }

  private List<String> eligibleNodes(UUID subnetId) {
    FabricNetworkEntity fabric = loadSubnet(subnetId).getFabricNetwork();
    if (fabric == null
        || fabric.getNodeCluster() == null
        || fabric.getNodeCluster().getNodes() == null) {
      return List.of();
    }
    return fabric.getNodeCluster().getNodes().stream()
        .map(node -> node.getName())
        .filter(name -> name != null && !name.isBlank())
        .toList();
  }

  private ResolvedNicAttachment resolveSubnetNic(UUID subnetId) {
    SubnetEntity subnet = loadSubnet(subnetId);
    if (subnet.getStatus() != SubnetStatus.ACTIVE
        || subnet.getProviderHandle() == null
        || subnet.getProviderHandle().isBlank()) {
      throw new IllegalStateException(
          "subnet " + subnetId + " is not active; VM create was not sent");
    }
    if (networkProviders == null) {
      throw new IllegalStateException("network provider registry is not configured");
    }
    ProviderEntity provider = networkProvider(subnet);
    NetworkProvider network =
        networkProviders.getNetworkProvider(
            provider.getId(),
            () ->
                new ProxmoxNetworkProvider(
                    provider.getEndpoint(), provider.getConnectionCredentials(), exclusiveWork));
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    NicAttachmentRef ref =
        new NicAttachmentRef(
            subnetId,
            subnet.getCidr(),
            subnet.getProviderHandle(),
            fabric != null ? fabric.getExternalId() : null,
            fabric != null && fabric.getType() != null ? fabric.getType().name() : null,
            List.of());
    return network
        .resolveNicAttachment(ref)
        .join()
        .withMtu(fabric != null ? fabric.getZoneMtu() : null);
  }

  private SubnetEntity loadSubnet(UUID subnetId) {
    if (subnetRepository == null) {
      throw new IllegalStateException("subnet repository is not configured");
    }
    // This runs without a transaction, so everything read below has to be loaded here.
    return subnetRepository
        .findWithFabricById(subnetId)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "subnet " + subnetId + " was not found; VM create was not sent"));
  }

  private static ProviderEntity networkProvider(SubnetEntity subnet) {
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    if (fabric == null
        || fabric.getNodeCluster() == null
        || fabric.getNodeCluster().getProvider() == null) {
      throw new IllegalStateException("subnet " + subnet.getId() + " has no network provider");
    }
    return fabric.getNodeCluster().getProvider();
  }
}
