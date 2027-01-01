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

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.NetworkOperationEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.NetworkOperationRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.providers.network.EdgeAttachmentGate;
import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry;
import com.yorel.muxon.providers.proxmox.ProxmoxNetworkProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import com.yorel.muxon.spi.queue.ProviderQueueMetadataKeys;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.edge.EdgeStateReconciler;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Executes provider network commands claimed from {@link CommandQueue} ({@code EntityType.SUBNET}
 * and, for edge reconciliation, {@code EntityType.VPC}).
 *
 * <p>Subnet provision drives {@code PENDING → ACTIVE/ERROR}; subnet delete cleans the provider
 * segment and reports back so core-services removes control-plane state only after confirmed
 * cleanup. Outcomes are recorded in {@code network_operation} (one row per attempt, redacted),
 * surfaced as entity events (the only path that mutates subnet rows in core-services), and mirrored
 * as task events for the orchestrator pipeline. Retryable failures re-enqueue a follow-up command
 * with an incremented attempt; terminal failures fail the subnet with an actionable diagnostic.
 */
@Service
public class NetworkTaskExecutor {

  private static final Logger logger = LoggerFactory.getLogger(NetworkTaskExecutor.class);

  private static final ObjectMapper SPEC_MAPPER = new ObjectMapper();

  /** Resolves the live network provider for a provider record ( seam for tests). */
  public interface NetworkProviderResolver {
    NetworkProvider resolve(ProviderEntity provider);
  }

  private final SubnetRepository subnetRepository;
  private final NetworkOperationRepository operationRepository;
  private final CommandQueue commandQueue;
  private final EntityEventQueue entityEventQueue;
  private final TaskEventQueue taskEventQueue;
  private final TenantAwareNetworkProviderRegistry providerRegistry;
  private final NetworkProviderResolver providerResolver;
  private final VlanReservationService vlanReservations;
  private EdgeAttachmentGate edgeAttachmentGate;
  private EdgeStateReconciler edgeStateReconciler;

  private int defaultExecutionTimeoutSeconds = 300;

  @Autowired
  public NetworkTaskExecutor(
      SubnetRepository subnetRepository,
      NetworkOperationRepository operationRepository,
      CommandQueue commandQueue,
      EntityEventQueue entityEventQueue,
      TaskEventQueue taskEventQueue,
      TenantAwareNetworkProviderRegistry providerRegistry,
      VlanReservationService vlanReservations,
      ExclusiveWork exclusiveWork) {
    this(
        subnetRepository,
        operationRepository,
        commandQueue,
        entityEventQueue,
        taskEventQueue,
        providerRegistry,
        provider ->
            providerRegistry.getNetworkProvider(
                provider.getId(),
                () ->
                    new ProxmoxNetworkProvider(
                        provider.getEndpoint(),
                        provider.getConnectionCredentials(),
                        exclusiveWork)),
        vlanReservations);
  }

  /** Test seam with an explicit provider resolver (Spring uses the {@code @Autowired} variant). */
  public NetworkTaskExecutor(
      SubnetRepository subnetRepository,
      NetworkOperationRepository operationRepository,
      CommandQueue commandQueue,
      EntityEventQueue entityEventQueue,
      TaskEventQueue taskEventQueue,
      TenantAwareNetworkProviderRegistry providerRegistry,
      NetworkProviderResolver providerResolver) {
    this(
        subnetRepository,
        operationRepository,
        commandQueue,
        entityEventQueue,
        taskEventQueue,
        providerRegistry,
        providerResolver,
        null);
  }

  /** Test seam; {@code vlanReservations} may be null when the command is not bridge/VLAN. */
  public NetworkTaskExecutor(
      SubnetRepository subnetRepository,
      NetworkOperationRepository operationRepository,
      CommandQueue commandQueue,
      EntityEventQueue entityEventQueue,
      TaskEventQueue taskEventQueue,
      TenantAwareNetworkProviderRegistry providerRegistry,
      NetworkProviderResolver providerResolver,
      VlanReservationService vlanReservations) {
    this.subnetRepository = subnetRepository;
    this.operationRepository = operationRepository;
    this.commandQueue = commandQueue;
    this.entityEventQueue = entityEventQueue;
    this.taskEventQueue = taskEventQueue;
    this.providerRegistry = providerRegistry;
    this.providerResolver = providerResolver;
    this.vlanReservations = vlanReservations;
  }

  @Value("${muxon.network.execution-timeout-seconds:300}")
  void setDefaultExecutionTimeoutSeconds(int seconds) {
    this.defaultExecutionTimeoutSeconds = seconds;
  }

  /**
   * Optional check that runs after the provider segment exists and before the subnet is marked
   * active. A rejection leaves the subnet non-active.
   */
  @Autowired(required = false)
  public void setEdgeAttachmentGate(EdgeAttachmentGate edgeAttachmentGate) {
    this.edgeAttachmentGate = edgeAttachmentGate;
  }

  @Autowired(required = false)
  public void setEdgeStateReconciler(EdgeStateReconciler edgeStateReconciler) {
    this.edgeStateReconciler = edgeStateReconciler;
  }

  @Transactional
  public void execute(CommandMessage entry) {
    String queueType = entry.queueType();
    logger.info(
        "Processing network command: id={}, queueType={}, entityId={}, correlationId={}",
        entry.id(),
        queueType,
        entry.entityId(),
        entry.correlationId());
    if (Objects.equals(queueType, NetworkQueueCommands.SUBNET_PROVISION)) {
      provision(entry);
      return;
    }
    if (Objects.equals(queueType, NetworkQueueCommands.SUBNET_DELETE)) {
      delete(entry);
      return;
    }
    if (Objects.equals(queueType, NetworkQueueCommands.EDGE_STATE_RECONCILE)) {
      reconcileEdge(entry);
      return;
    }
    commandQueue.markFailed(entry, "Unknown network queue type: " + queueType);
  }

  private void reconcileEdge(CommandMessage entry) {
    UUID vpcId = entry.entityId();
    if (vpcId == null || edgeStateReconciler == null) {
      commandQueue.markFailed(
          entry, vpcId == null ? "Edge command carries no VPC id" : "Edge is not configured");
      return;
    }
    int attempt = parseAttempt(entry);
    try {
      if (edgeStateReconciler.reconcile(vpcId) || lastEdgeOperationFailed(vpcId)) {
        recordEdgeOperation(vpcId, attempt, "SUCCEEDED", null, null);
      }
      commandQueue.markCompleted(entry);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      NetworkRetryPolicy.Decision decision = NetworkRetryPolicy.classify(e, attempt);
      String category = decision.category();
      String message = decision.redactedMessage();
      logger.warn(
          "Edge reconcile failed: vpcId={}, attempt={}, retry={}, category={}, message={}",
          vpcId,
          attempt,
          decision.retryable(),
          category,
          message);
      if (decision.retryable()) {
        recordEdgeOperation(vpcId, attempt, "RETRYING", category, message);
        reenqueue(
            entry,
            EntityType.VPC,
            vpcId,
            NetworkQueueCommands.EDGE_STATE_RECONCILE,
            attempt + 1,
            decision);
        commandQueue.markCompleted(entry);
        return;
      }
      recordEdgeOperation(vpcId, attempt, "FAILED", category, message);
      if (!(e instanceof EdgeStateReconciler.NoEdgeNodeException)) {
        edgeStateReconciler.markFailed(vpcId);
      }
      commandQueue.markFailed(entry, message);
    }
  }

  private boolean lastEdgeOperationFailed(UUID vpcId) {
    return operationRepository
        .findFirstByResourceTypeAndResourceIdOrderByCreatedAtDesc("VPC", vpcId)
        .filter(last -> !"SUCCEEDED".equals(last.getStatus()))
        .isPresent();
  }

  /** The periodic run repeats a lasting failure, which is only worth one row. */
  private void recordEdgeOperation(
      UUID vpcId, int attempt, String status, String category, String message) {
    boolean repeated =
        "FAILED".equals(status)
            && operationRepository
                .findFirstByResourceTypeAndResourceIdOrderByCreatedAtDesc("VPC", vpcId)
                .filter(last -> status.equals(last.getStatus()))
                .filter(last -> Objects.equals(message, last.getErrorMessage()))
                .isPresent();
    if (!repeated) {
      recordOperation(
          "VPC",
          vpcId,
          NetworkQueueCommands.EDGE_STATE_RECONCILE,
          attempt,
          status,
          category,
          message,
          null);
    }
  }

  private void provision(CommandMessage entry) {
    UUID subnetId = requiredSubnetId(entry);
    if (subnetId == null) {
      return;
    }
    int attempt = parseAttempt(entry);
    SubnetEntity subnet = subnetRepository.findById(subnetId).orElse(null);
    if (subnet == null) {
      commandQueue.markFailed(entry, "Subnet not found: " + subnetId);
      return;
    }
    if (subnet.getStatus() == SubnetStatus.ACTIVE && subnet.getProviderHandle() != null) {
      logger.info("Subnet {} already provisioned; adopting existing segment", subnetId);
      commandQueue.markCompleted(entry);
      return;
    }
    if (subnet.getStatus() == SubnetStatus.DELETING) {
      commandQueue.markFailed(entry, "Subnet " + subnetId + " is being deleted");
      return;
    }

    ProviderEntity provider = providerFor(subnet, entry);
    if (provider == null) {
      return;
    }
    publishTaskEvent(
        entry.id(),
        TaskEventTypes.STARTED,
        Map.of("subnetId", subnetId.toString(), "attempt", attempt));

    Integer reservedVlan = null;
    SubnetSpec spec;
    try {
      reservedVlan = reserveBridgeVlan(subnet);
      spec = buildSpec(subnet, provider, reservedVlan);
    } catch (IllegalArgumentException | IllegalStateException e) {
      releaseVlan(subnet);
      // Malformed control-plane state (e.g. unparseable fabric config): fail the command
      // terminally rather than leaving it claimed forever.
      NetworkRetryPolicy.Decision decision = NetworkRetryPolicy.classify(e, attempt);
      subnet.setStatus(SubnetStatus.ERROR);
      subnetRepository.save(subnet);
      recordOperation(
          subnetId,
          "SUBNET_PROVISION",
          attempt,
          "FAILED",
          decision.category(),
          decision.redactedMessage(),
          null);
      entityEventQueue.publishEntityEvent(
          EntityType.SUBNET,
          subnetId,
          EntityEventTypes.SUBNET_PROVISIONING_FAILED,
          entry.id(),
          Map.of(
              NetworkQueuePayloadKeys.ERROR_CATEGORY, decision.category(),
              NetworkQueuePayloadKeys.ERROR_MESSAGE, decision.redactedMessage()));
      commandQueue.markFailed(entry, decision.redactedMessage());
      return;
    }
    try {
      int timeout = executionTimeout(entry);
      String handle =
          providerResolver
              .resolve(provider)
              .createSubnetSegment(spec)
              .get(timeout, TimeUnit.SECONDS);
      if (edgeAttachmentGate != null) {
        edgeAttachmentGate.beforeActivate(spec);
      }
      subnet.setStatus(SubnetStatus.ACTIVE);
      subnet.setProviderHandle(handle);
      subnetRepository.save(subnet);
      if (reservedVlan != null) {
        activateVlan(subnet);
      }
      recordOperation(subnetId, "SUBNET_PROVISION", attempt, "SUCCEEDED", null, null, null);
      entityEventQueue.publishEntityEvent(
          EntityType.SUBNET,
          subnetId,
          EntityEventTypes.SUBNET_PROVISIONED,
          entry.id(),
          Map.of(NetworkQueuePayloadKeys.PROVIDER_HANDLE, handle == null ? "" : handle));
      publishTaskEvent(
          entry.id(),
          TaskEventTypes.COMPLETED,
          Map.of(
              "subnetId",
              subnetId.toString(),
              NetworkQueuePayloadKeys.PROVIDER_HANDLE,
              handle == null ? "" : handle));
      commandQueue.markCompleted(entry);
      logger.info("Subnet provisioned: subnetId={}, handle={}", subnetId, handle);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      NetworkRetryPolicy.Decision decision = NetworkRetryPolicy.classify(e, attempt);
      if (decision.retryable()) {
        recordOperation(
            subnetId,
            "SUBNET_PROVISION",
            attempt,
            "RETRYING",
            decision.category(),
            decision.redactedMessage(),
            null);
        reenqueue(entry, subnetId, NetworkQueueCommands.SUBNET_PROVISION, attempt + 1, decision);
        commandQueue.markCompleted(entry);
        logger.info(
            "Subnet provision retryable, re-enqueued: subnetId={}, attempt={}, delay={}s, category={}",
            subnetId,
            attempt + 1,
            decision.delaySeconds(),
            decision.category());
      } else {
        subnet.setStatus(SubnetStatus.ERROR);
        subnetRepository.save(subnet);
        recordOperation(
            subnetId,
            "SUBNET_PROVISION",
            attempt,
            "FAILED",
            decision.category(),
            decision.redactedMessage(),
            null);
        entityEventQueue.publishEntityEvent(
            EntityType.SUBNET,
            subnetId,
            EntityEventTypes.SUBNET_PROVISIONING_FAILED,
            entry.id(),
            Map.of(
                NetworkQueuePayloadKeys.ERROR_CATEGORY, decision.category(),
                NetworkQueuePayloadKeys.ERROR_MESSAGE, decision.redactedMessage()));
        publishTaskEvent(
            entry.id(),
            TaskEventTypes.FAILED,
            Map.of(
                "subnetId",
                subnetId.toString(),
                NetworkQueuePayloadKeys.ERROR_MESSAGE,
                decision.redactedMessage()));
        releaseVlan(subnet);
        commandQueue.markFailed(entry, decision.redactedMessage());
      }
    }
  }

  private void delete(CommandMessage entry) {
    UUID subnetId = requiredSubnetId(entry);
    if (subnetId == null) {
      return;
    }
    int attempt = parseAttempt(entry);
    SubnetEntity subnet = subnetRepository.findById(subnetId).orElse(null);
    if (subnet == null) {
      // Already removed: repeated delete is idempotent.
      logger.info("Subnet {} already removed; delete is a no-op", subnetId);
      commandQueue.markCompleted(entry);
      return;
    }
    String handle = subnet.getProviderHandle();
    // Without a handle the creation did not finish, but it may have left objects behind.
    boolean unfinished = handle == null || handle.isBlank();
    if (unfinished && !hasProxmoxProvider(subnet)) {
      publishDeleted(entry, subnetId, "");
      releaseVlan(subnet);
      commandQueue.markCompleted(entry);
      return;
    }
    ProviderEntity provider = providerFor(subnet, entry);
    if (provider == null) {
      return;
    }
    publishTaskEvent(
        entry.id(),
        TaskEventTypes.STARTED,
        Map.of("subnetId", subnetId.toString(), "attempt", attempt));
    try {
      int timeout = executionTimeout(entry);
      NetworkProvider network = providerResolver.resolve(provider);
      (unfinished
              ? network.deleteUnfinishedSegment(buildSpec(subnet, provider, null))
              : network.deleteSubnetSegment(handle))
          .get(timeout, TimeUnit.SECONDS);
      recordOperation(subnetId, "SUBNET_DELETE", attempt, "SUCCEEDED", null, null, null);
      publishDeleted(entry, subnetId, handle);
      releaseVlan(subnet);
      commandQueue.markCompleted(entry);
      logger.info("Subnet segment deleted: subnetId={}, handle={}", subnetId, handle);
    } catch (Exception e) {
      Interruptions.rethrow(e);
      NetworkRetryPolicy.Decision decision = NetworkRetryPolicy.classify(e, attempt);
      if (decision.retryable()) {
        recordOperation(
            subnetId,
            "SUBNET_DELETE",
            attempt,
            "RETRYING",
            decision.category(),
            decision.redactedMessage(),
            null);
        reenqueue(entry, subnetId, NetworkQueueCommands.SUBNET_DELETE, attempt + 1, decision);
        commandQueue.markCompleted(entry);
        logger.info(
            "Subnet delete retryable, re-enqueued: subnetId={}, attempt={}, category={}",
            subnetId,
            attempt + 1,
            decision.category());
      } else {
        subnet.setStatus(SubnetStatus.ERROR);
        subnetRepository.save(subnet);
        recordOperation(
            subnetId,
            "SUBNET_DELETE",
            attempt,
            "FAILED",
            decision.category(),
            decision.redactedMessage(),
            null);
        entityEventQueue.publishEntityEvent(
            EntityType.SUBNET,
            subnetId,
            EntityEventTypes.SUBNET_DELETION_FAILED,
            entry.id(),
            Map.of(
                NetworkQueuePayloadKeys.ERROR_CATEGORY, decision.category(),
                NetworkQueuePayloadKeys.ERROR_MESSAGE, decision.redactedMessage()));
        publishTaskEvent(
            entry.id(),
            TaskEventTypes.FAILED,
            Map.of(
                "subnetId",
                subnetId.toString(),
                NetworkQueuePayloadKeys.ERROR_MESSAGE,
                decision.redactedMessage()));
        commandQueue.markFailed(entry, decision.redactedMessage());
      }
    }
  }

  private static boolean hasProxmoxProvider(SubnetEntity subnet) {
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    return fabric != null
        && fabric.getNodeCluster() != null
        && fabric.getNodeCluster().getProvider() != null
        && fabric.getNodeCluster().getProvider().getType() == ProviderType.PROXMOX;
  }

  private void publishDeleted(CommandMessage entry, UUID subnetId, String handle) {
    entityEventQueue.publishEntityEvent(
        EntityType.SUBNET,
        subnetId,
        EntityEventTypes.SUBNET_DELETED,
        entry.id(),
        Map.of(NetworkQueuePayloadKeys.PROVIDER_HANDLE, handle == null ? "" : handle));
    publishTaskEvent(entry.id(), TaskEventTypes.COMPLETED, Map.of("subnetId", subnetId.toString()));
  }

  private ProviderEntity providerFor(SubnetEntity subnet, CommandMessage entry) {
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    if (fabric == null) {
      return withoutProvider(
          subnet,
          entry,
          "INVALID_CONFIGURATION",
          "Subnet " + subnet.getId() + " has no fabric network");
    }
    ProviderEntity provider =
        fabric.getNodeCluster() != null ? fabric.getNodeCluster().getProvider() : null;
    if (provider == null) {
      return withoutProvider(
          subnet,
          entry,
          "INVALID_CONFIGURATION",
          "Fabric network " + fabric.getId() + " has no provider");
    }
    if (provider.getType() != ProviderType.PROXMOX) {
      return withoutProvider(
          subnet,
          entry,
          "UNSUPPORTED",
          "Subnet provisioning is not supported for provider type "
              + provider.getType()
              + " (subnet "
              + subnet.getId()
              + ")");
    }
    return provider;
  }

  /** Ends the command with a visible reason, so the subnet does not wait forever. */
  private ProviderEntity withoutProvider(
      SubnetEntity subnet, CommandMessage entry, String category, String message) {
    recordOperation(
        subnet.getId(), entry.queueType(), parseAttempt(entry), "FAILED", category, message, null);
    subnet.setStatus(SubnetStatus.ERROR);
    subnetRepository.save(subnet);
    commandQueue.markFailed(entry, message);
    return null;
  }

  private Integer reserveBridgeVlan(SubnetEntity subnet) {
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    if (fabric == null || fabric.getConfig() == null || fabric.getConfig().isBlank()) {
      return null;
    }
    FabricNetworkConfig config = FabricNetworkConfigCodec.parse(fabric.getConfig());
    if (!(config instanceof FabricNetworkConfig.BridgeVlan vlan)) {
      return null;
    }
    if (vlanReservations == null) {
      throw new IllegalStateException(
          "bridge/VLAN subnet "
              + subnet.getId()
              + " cannot reserve a tag: VLAN allocator is not configured");
    }
    return vlanReservations.reserveOrAdopt(
        fabric.getId(),
        subnet.getId(),
        vlan.vlanPool().start(),
        vlan.vlanPool().end(),
        vlan.excludedVlans());
  }

  private void activateVlan(SubnetEntity subnet) {
    if (vlanReservations == null || subnet.getFabricNetwork() == null) {
      return;
    }
    vlanReservations.activate(subnet.getFabricNetwork().getId(), subnet.getId());
  }

  private void releaseVlan(SubnetEntity subnet) {
    if (vlanReservations == null || subnet.getFabricNetwork() == null) {
      return;
    }
    try {
      vlanReservations.release(subnet.getFabricNetwork().getId(), subnet.getId());
    } catch (RuntimeException e) {
      logger.warn(
          "Failed to release VLAN reservation for subnet {}: {}", subnet.getId(), e.getMessage());
    }
  }

  private SubnetSpec buildSpec(
      SubnetEntity subnet, ProviderEntity provider, Integer allocatedVlan) {
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    return new SubnetSpec(
        subnet.getId(),
        subnet.getName(),
        subnet.getCidr(),
        subnet.getGatewayIp(),
        subnet.getDnsServers() == null ? List.of() : List.copyOf(subnet.getDnsServers()),
        fabric != null ? fabric.getExternalId() : null,
        fabric != null && fabric.getType() != null ? fabric.getType().name() : null,
        provider.getId(),
        subnet.getVpc() != null ? subnet.getVpc().getId() : null,
        parseFabricConfig(fabric),
        eligibleNodeNames(fabric),
        allocatedVlan);
  }

  private Map<String, Object> parseFabricConfig(FabricNetworkEntity fabric) {
    String json = fabric != null ? fabric.getConfig() : null;
    if (json == null || json.isBlank()) {
      return Map.of();
    }
    try {
      Map<String, Object> parsed = SPEC_MAPPER.readValue(json, Map.class);
      return parsed == null ? Map.of() : Map.copyOf(parsed);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(
          "fabric network "
              + (fabric != null ? fabric.getId() : "?")
              + " has unparseable config JSON: "
              + e.getMessage(),
          e);
    }
  }

  private List<String> eligibleNodeNames(FabricNetworkEntity fabric) {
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

  private void recordOperation(
      UUID subnetId,
      String operation,
      int attempt,
      String status,
      String category,
      String message,
      String providerTaskId) {
    recordOperation(
        "SUBNET", subnetId, operation, attempt, status, category, message, providerTaskId);
  }

  private void recordOperation(
      String resourceType,
      UUID resourceId,
      String operation,
      int attempt,
      String status,
      String category,
      String message,
      String providerTaskId) {
    NetworkOperationEntity row = new NetworkOperationEntity();
    row.setResourceType(resourceType);
    row.setResourceId(resourceId);
    row.setOperation(operation);
    row.setAttempt(attempt);
    row.setStatus(status);
    row.setErrorCategory(category);
    row.setErrorMessage(message);
    row.setProviderTaskId(providerTaskId);
    operationRepository.save(row);
  }

  private void reenqueue(
      CommandMessage entry,
      UUID subnetId,
      String queueType,
      int nextAttempt,
      NetworkRetryPolicy.Decision decision) {
    reenqueue(entry, EntityType.SUBNET, subnetId, queueType, nextAttempt, decision);
  }

  private void reenqueue(
      CommandMessage entry,
      EntityType entityType,
      UUID entityId,
      String queueType,
      int nextAttempt,
      NetworkRetryPolicy.Decision decision) {
    Map<String, Object> payload = new HashMap<>(entry.payload());
    payload.put(NetworkQueuePayloadKeys.ATTEMPT, nextAttempt);
    Map<String, String> metadata = new HashMap<>(entry.metadata());
    metadata.put("retryAfterSeconds", String.valueOf(decision.delaySeconds()));
    metadata.put("retryCategory", decision.category());
    commandQueue.sendCommand(
        CommandMessage.builder()
            .queueType(queueType)
            .entityType(entityType)
            .entityId(entityId)
            .payload(payload)
            .metadata(metadata)
            .source(entry.source())
            .actorType(entry.actorType())
            .actorUserId(entry.actorUserId())
            .actorService("core-worker")
            .correlationId(entry.correlationId())
            .createdAt(Instant.now())
            .build());
  }

  private void publishTaskEvent(UUID taskId, String eventType, Map<String, Object> payload) {
    taskEventQueue.publishTaskEvent(taskId, eventType, payload);
  }

  private UUID requiredSubnetId(CommandMessage entry) {
    Object raw = entry.payload().get(NetworkQueuePayloadKeys.SUBNET_ID);
    if (raw == null) {
      raw = entry.entityId() != null ? entry.entityId().toString() : null;
    }
    if (raw == null) {
      commandQueue.markFailed(entry, "Network command carries no subnet id");
      return null;
    }
    try {
      return UUID.fromString(raw.toString());
    } catch (IllegalArgumentException e) {
      commandQueue.markFailed(entry, "Network command carries an invalid subnet id: " + raw);
      return null;
    }
  }

  private int parseAttempt(CommandMessage entry) {
    Object raw = entry.payload().get(NetworkQueuePayloadKeys.ATTEMPT);
    if (raw instanceof Number number) {
      return Math.max(1, number.intValue());
    }
    if (raw != null) {
      try {
        return Math.max(1, Integer.parseInt(raw.toString()));
      } catch (NumberFormatException ignored) {
        // Fall through to default.
      }
    }
    return 1;
  }

  private int executionTimeout(CommandMessage entry) {
    String raw = entry.metadata().get(ProviderQueueMetadataKeys.EXECUTION_TIMEOUT_SECONDS);
    if (raw != null && !raw.isBlank()) {
      try {
        int seconds = Integer.parseInt(raw.trim());
        if (seconds > 0) {
          return seconds;
        }
      } catch (NumberFormatException ignored) {
        // Fall through to default.
      }
    }
    return defaultExecutionTimeoutSeconds;
  }
}
