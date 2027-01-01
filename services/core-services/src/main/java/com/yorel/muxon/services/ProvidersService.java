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
package com.yorel.muxon.services;

import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.AdditionalEndpoint;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.NodeAddress;
import com.yorel.muxon.api.model.Provider;
import com.yorel.muxon.api.model.ProviderCapabilities;
import com.yorel.muxon.api.model.ProviderConnectionTestResult;
import com.yorel.muxon.api.model.ProviderCreate;
import com.yorel.muxon.api.model.ProviderList;
import com.yorel.muxon.api.model.ProviderStatus;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.ProviderUpdate;
import com.yorel.muxon.api.model.ResourceLimits;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.common.tls.HypervisorTls;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Service for managing infrastructure providers. */
@Service
public class ProvidersService {

  private static final Logger logger = LoggerFactory.getLogger(ProvidersService.class);

  @Autowired private ProviderRepository providerRepository;

  @Autowired private ProxmoxClusterCheck clusterCheck;

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private FabricNetworkRepository fabricNetworkRepository;

  @Autowired private QueueEntryRepository queueEntryRepository;

  @Autowired private CommandQueue commandQueue;

  @Autowired
  private com.yorel.muxon.services.storage.ProviderStorageDiscoveryService storageDiscoveryService;

  private static final String META_CORRELATION_ID = "connectionTestCorrelationId";
  private static final String META_MESSAGE = "connectionTestMessage";
  private static final String META_LATENCY_MS = "connectionTestLatencyMs";

  /** Create a new provider */
  public Provider createProvider(ProviderCreate request) {
    logger.info("Creating provider: {}", request.getName());

    // Validate provider name uniqueness
    if (providerRepository.existsByNameIgnoreCaseAndIdNot(request.getName(), null)) {
      throw new IllegalArgumentException(
          "Provider with name '" + request.getName() + "' already exists");
    }

    // Validate endpoint format based on provider type
    validateEndpointFormat(request.getType(), request.getEndpoint());

    // Validate credentials based on provider type
    validateCredentials(request.getType(), request.getCredentials());

    // Create provider entity
    // Let JPA/Hibernate generate the ID to avoid optimistic locking issues
    ProviderEntity entity = new ProviderEntity();
    entity.setName(request.getName());
    entity.setType(request.getType());
    entity.setEndpoint(request.getEndpoint());
    entity.setCredentials(request.getCredentials());
    setAdditionalEndpoints(entity, request.getAdditionalEndpoints());
    entity.setMetadata(
        request.getMetadata() != null ? new HashMap<>(request.getMetadata()) : new HashMap<>());
    entity.setStatus(ProviderStatus.CONNECTING.name());

    // Save to database
    ProviderEntity savedEntity = providerRepository.save(entity);

    // Provider add path must validate connectivity before returning success.
    ProviderConnectionTestResult testResult = testProviderConnection(savedEntity.getId());
    if (!Boolean.TRUE.equals(testResult.getSuccess())) {
      providerRepository.delete(savedEntity);
      throw new IllegalArgumentException("Unable to add provider: " + testResult.getMessage());
    }

    // For Proxmox, capability discovery runs asynchronously in orchestrator.
    UUID providerId = savedEntity.getId();
    if (savedEntity.getType() == ProviderType.PROXMOX) {
      enqueueCapabilitiesDiscovery(providerId);
    }

    // Auto-discover storage for the provider
    try {
      UUID storageTaskId = storageDiscoveryService.enqueueStorageDiscovery(providerId);
      logger.info(
          "Auto-enqueued storage discovery for provider {}: taskId={}", providerId, storageTaskId);
    } catch (Exception e) {
      logger.warn(
          "Failed to enqueue storage discovery for provider {}: {}", providerId, e.getMessage());
      // Don't fail provider creation if storage discovery fails
    }

    savedEntity =
        providerRepository
            .findById(providerId)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Provider not found after creation: " + providerId));

    logger.info("Provider created successfully: {}", savedEntity.getId());
    return mapEntityToApi(savedEntity);
  }

  /** Get a provider by ID */
  @Transactional(readOnly = true)
  public Provider getProvider(UUID providerId) {
    logger.debug("Getting provider: {}", providerId);
    return providerRepository
        .findById(providerId)
        .map(this::mapEntityToApi)
        .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));
  }

  /** Get provider entity by ID. */
  @Transactional(readOnly = true)
  public ProviderEntity getProviderEntity(UUID providerId) {
    return providerRepository
        .findById(providerId)
        .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));
  }

  /** List providers with pagination and filtering */
  @Transactional(readOnly = true)
  public ProviderList listProviders(
      Integer page, Integer perPage, ProviderType type, ProviderStatus status, String sort) {
    logger.debug(
        "Listing providers: page={}, perPage={}, type={}, status={}", page, perPage, type, status);

    // Query providers
    List<ProviderEntity> allProviders;
    if (type != null && status != null) {
      allProviders = providerRepository.findByTypeAndStatus(type, status.name());
    } else if (type != null) {
      allProviders = providerRepository.findByType(type);
    } else if (status != null) {
      allProviders = providerRepository.findByStatus(status.name());
    } else {
      allProviders = providerRepository.findAll();
    }

    // Sort providers
    String sortField = sort != null ? sort : "createdAt";
    List<ProviderEntity> sortedProviders =
        allProviders.stream()
            .sorted(
                (a, b) -> {
                  int cmp = 0;
                  if ("name".equals(sortField)) {
                    cmp = a.getName().compareToIgnoreCase(b.getName());
                  } else if ("type".equals(sortField)) {
                    cmp = a.getType().compareTo(b.getType());
                  } else if ("status".equals(sortField)) {
                    cmp = a.getStatus().compareTo(b.getStatus());
                  } else {
                    cmp = a.getCreatedAt().compareTo(b.getCreatedAt());
                  }
                  return cmp; // Default ascending, will reverse below
                })
            .collect(Collectors.toList());

    // Reverse for descending order
    java.util.Collections.reverse(sortedProviders);

    // Apply pagination
    int total = sortedProviders.size();
    int startIndex = (page - 1) * perPage;
    int endIndex = Math.min(startIndex + perPage, total);
    List<ProviderEntity> paginatedProviders = sortedProviders.subList(startIndex, endIndex);

    // Map to API models
    List<Provider> items = paginatedProviders.stream().map(this::mapEntityToApi).toList();

    ProviderList result = new ProviderList();
    result.setTotal(total);
    result.setPage(page);
    result.setPerPage(perPage);
    result.setItems(items);

    return result;
  }

  /** Replace all provider configuration */
  @Transactional
  public Provider replaceProvider(UUID providerId, ProviderUpdate request) {
    logger.info("Replacing provider: {}", providerId);

    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    // Check name uniqueness if name is being changed
    if (request.getName() != null && !request.getName().equals(entity.getName())) {
      if (providerRepository.existsByNameIgnoreCaseAndIdNot(request.getName(), providerId)) {
        throw new IllegalArgumentException(
            "Provider with name '" + request.getName() + "' already exists");
      }
    }

    // Validate endpoint format if being changed
    if (request.getEndpoint() != null) {
      validateEndpointFormat(entity.getType(), request.getEndpoint());
    }

    // Validate credentials if being changed
    if (request.getCredentials() != null) {
      validateCredentials(entity.getType(), request.getCredentials());
    }

    // Update entity
    if (request.getName() != null) {
      entity.setName(request.getName());
    }
    if (request.getEndpoint() != null) {
      entity.setEndpoint(request.getEndpoint());
    }
    if (request.getCredentials() != null) {
      entity.setCredentials(request.getCredentials());
    }
    setAdditionalEndpoints(entity, request.getAdditionalEndpoints());
    if (request.getMetadata() != null) {
      entity.setMetadata(request.getMetadata());
    }
    entity.setUpdatedAt(Instant.now());

    ProviderEntity savedEntity = providerRepository.save(entity);

    logger.info("Provider replaced successfully: {}", savedEntity.getId());
    return mapEntityToApi(savedEntity);
  }

  /** Partially update provider */
  @Transactional
  public Provider updateProvider(UUID providerId, ProviderUpdate request) {
    logger.info("Updating provider: {}", providerId);

    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    // Check name uniqueness if name is being changed
    if (request.getName() != null && !request.getName().equals(entity.getName())) {
      if (providerRepository.existsByNameIgnoreCaseAndIdNot(request.getName(), providerId)) {
        throw new IllegalArgumentException(
            "Provider with name '" + request.getName() + "' already exists");
      }
    }

    // Validate endpoint format if being changed
    if (request.getEndpoint() != null) {
      validateEndpointFormat(entity.getType(), request.getEndpoint());
    }

    // Credentials left out of the request keep their stored values
    Map<String, String> credentials = null;
    if (request.getCredentials() != null) {
      credentials = mergeCredentials(entity.getCredentials(), request.getCredentials());
      validateCredentials(entity.getType(), credentials);
    }

    // Update only provided fields
    if (request.getName() != null) {
      entity.setName(request.getName());
    }
    if (request.getEndpoint() != null) {
      entity.setEndpoint(request.getEndpoint());
    }
    if (credentials != null) {
      entity.setCredentials(credentials);
    }
    setAdditionalEndpoints(entity, request.getAdditionalEndpoints());
    if (request.getMetadata() != null) {
      entity.setMetadata(request.getMetadata());
    }
    entity.setUpdatedAt(Instant.now());

    ProviderEntity savedEntity = providerRepository.save(entity);

    logger.info("Provider updated successfully: {}", savedEntity.getId());
    return mapEntityToApi(savedEntity);
  }

  /** Delete a provider */
  @Transactional
  public void deleteProvider(UUID providerId) {
    logger.info("Deleting provider: {}", providerId);

    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    List<String> datacenters =
        datacenterRepository.findByNodeCluster_Provider_IdOrderByName(providerId).stream()
            .map(DatacenterEntity::getName)
            .toList();
    if (!datacenters.isEmpty()) {
      throw new IllegalStateException(
          String.format(
              "Provider %s is still used by datacenters: %s. Delete them first.",
              entity.getName(), String.join(", ", datacenters)));
    }

    // Fabric networks are managed through a datacenter, and none is left to do that.
    fabricNetworkRepository.deleteAllByProviderId(providerId);

    // Delete from database
    providerRepository.delete(entity);

    logger.info("Provider deleted successfully: {}", providerId);
  }

  /** Test provider connection */
  public ProviderConnectionTestResult testProviderConnection(UUID providerId) {
    logger.info("Testing provider connection: {}", providerId);

    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    String correlationId = UUID.randomUUID().toString();

    // Mark provider as CONNECTING and attach correlation metadata.
    entity.setStatus(ProviderStatus.CONNECTING.name());
    if (entity.getMetadata() == null) {
      entity.setMetadata(new HashMap<>());
    }
    entity.getMetadata().put(META_CORRELATION_ID, correlationId);
    entity.getMetadata().remove(META_MESSAGE);
    entity.getMetadata().remove(META_LATENCY_MS);
    entity.setUpdatedAt(Instant.now());
    providerRepository.save(entity);

    // Enqueue provider connection test command for the orchestrator.
    CommandMessage command =
        CommandMessage.builder()
            .queueType(ProviderQueueCommands.CONNECTION_TEST)
            .entityType(EntityType.PROVIDER)
            .entityId(providerId)
            .payload(Map.of())
            .metadata(Map.of("source", "api"))
            .source("core-services")
            .actorType("USER")
            .actorService("api")
            .createdAt(Instant.now())
            .correlationId(correlationId)
            .build();

    UUID commandId = commandQueue.sendCommand(command);
    logger.info(
        "Enqueued provider connection test command: providerId={}, commandId={}, correlationId={}",
        providerId,
        commandId,
        correlationId);

    long deadline = System.currentTimeMillis() + 30_000L;
    while (System.currentTimeMillis() < deadline) {
      QueueEntryRepository.QueueStatusErrorProjection queueState =
          queueEntryRepository.findStatusAndErrorById(commandId).orElse(null);
      QueueStatus queueStatus = queueState != null ? queueState.getStatus() : null;

      ProviderRepository.ProviderConnectionStateProjection current =
          providerRepository
              .findConnectionStateById(providerId)
              .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));
      Map<String, String> currentMetadata =
          current.getMetadata() != null ? current.getMetadata() : Map.of();
      String currentCorrelationId = currentMetadata.get(META_CORRELATION_ID);
      if (queueStatus == QueueStatus.COMPLETED || queueStatus == QueueStatus.FAILED) {
        ProviderStatus status = ProviderStatus.valueOf(current.getStatus());
        if (status != ProviderStatus.CONNECTING) {
          return mapConnectionTestResult(current, status);
        }
      }
      if (correlationId.equals(currentCorrelationId)) {
        ProviderStatus status = ProviderStatus.valueOf(current.getStatus());
        if (status != ProviderStatus.CONNECTING) {
          return mapConnectionTestResult(current, status);
        }
      }

      try {
        Thread.sleep(500);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        break;
      }
    }

    // Timeout: mark as ERROR so callers get a deterministic failure.
    ProviderEntity timedOut =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    timedOut.setStatus(ProviderStatus.ERROR.name());
    String timeoutMessage = buildConnectionTimeoutMessage(providerId, commandId);
    logger.error(
        "Provider connection test timed out: providerId={}, commandId={}, correlationId={}",
        providerId,
        commandId,
        correlationId);
    timedOut.getMetadata().put(META_MESSAGE, timeoutMessage);
    timedOut.getMetadata().put(META_LATENCY_MS, "0");
    timedOut.setUpdatedAt(Instant.now());
    providerRepository.save(timedOut);

    ProviderConnectionTestResult result = new ProviderConnectionTestResult();
    result.setSuccess(false);
    result.setStatus(ProviderStatus.ERROR);
    result.setMessage(timeoutMessage);
    result.setCapabilities(null);
    result.setLatencyMs(null);
    return result;
  }

  private String buildConnectionTimeoutMessage(UUID providerId, UUID commandId) {
    QueueEntryRepository.QueueStatusErrorProjection queueState =
        queueEntryRepository.findStatusAndErrorById(commandId).orElse(null);
    QueueStatus status = queueState != null ? queueState.getStatus() : null;
    String errorMessage = queueState != null ? queueState.getErrorMessage() : null;

    StringBuilder message =
        new StringBuilder("Connection test timed out for provider ")
            .append(providerId)
            .append(" (commandId: ")
            .append(commandId)
            .append(")");
    if (status != null) {
      message.append(" (queue status: ").append(status).append(")");
    } else {
      message.append(" (queue entry not found)");
    }
    if (errorMessage != null && !errorMessage.isBlank()) {
      message.append(" - queue error: ").append(errorMessage);
    }
    return message.toString();
  }

  private void enqueueCapabilitiesDiscovery(UUID providerId) {
    CommandMessage command =
        CommandMessage.builder()
            .queueType(ProviderQueueCommands.CAPABILITIES_DISCOVERY)
            .entityType(EntityType.PROVIDER)
            .entityId(providerId)
            .payload(Map.of())
            .metadata(Map.of("source", "api"))
            .source("core-services")
            .actorType("USER")
            .actorService("api")
            .createdAt(Instant.now())
            .correlationId(UUID.randomUUID().toString())
            .build();

    commandQueue.sendCommand(command);
  }

  private ProviderConnectionTestResult mapConnectionTestResult(
      ProviderRepository.ProviderConnectionStateProjection entity, ProviderStatus status) {
    ProviderConnectionTestResult result = new ProviderConnectionTestResult();
    boolean success = status == ProviderStatus.ACTIVE;
    result.setSuccess(success);
    result.setStatus(status);

    Map<String, String> metadata = entity.getMetadata() != null ? entity.getMetadata() : Map.of();
    String message = metadata.get(META_MESSAGE);
    result.setMessage(
        message != null
            ? message
            : (success ? "Successfully connected to provider" : "Connection failed"));

    String latencyStr = metadata.get(META_LATENCY_MS);
    if (latencyStr != null) {
      try {
        result.setLatencyMs(Integer.parseInt(latencyStr));
      } catch (NumberFormatException ignored) {
        result.setLatencyMs(null);
      }
    } else {
      result.setLatencyMs(null);
    }

    result.setCapabilities(success ? mapEntityCapabilitiesToApi(entity.getCapabilities()) : null);
    return result;
  }

  /** Get provider capabilities */
  @Transactional(readOnly = true)
  public ProviderCapabilities getProviderCapabilities(UUID providerId, Boolean refresh) {
    logger.debug("Getting provider capabilities: {}, refresh={}", providerId, refresh);

    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    // Return cached capabilities (live discovery is done by orchestrator)
    return mapEntityCapabilitiesToApi(entity.getCapabilities());
  }

  /** The nodes of the provider's cluster, to choose additional endpoints from. */
  public List<NodeAddress> listNodeAddresses(UUID providerId) {
    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));
    if (entity.getType() != ProviderType.PROXMOX) {
      return List.of();
    }
    return clusterCheck.nodes(entity.getEndpoint(), entity.getConnectionCredentials()).stream()
        .map(n -> new NodeAddress(n.name(), n.endpoint(), n.online(), n.inUse()))
        .toList();
  }

  /** Get provider metadata */
  @Transactional(readOnly = true)
  public Map<String, String> getProviderMetadata(UUID providerId) {
    logger.debug("Getting provider metadata: {}", providerId);
    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));
    return entity.getMetadata();
  }

  /** Update provider metadata */
  @Transactional
  public Map<String, String> updateProviderMetadata(UUID providerId, Map<String, String> metadata) {
    logger.info("Updating provider metadata: {}", providerId);

    ProviderEntity entity =
        providerRepository
            .findById(providerId)
            .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));

    entity.setMetadata(metadata);
    entity.setUpdatedAt(Instant.now());

    ProviderEntity savedEntity = providerRepository.save(entity);

    logger.info("Provider metadata updated successfully: {}", providerId);
    return savedEntity.getMetadata();
  }

  /** Checks the list only when it changes, so that a node that is down blocks no other change. */
  private void setAdditionalEndpoints(ProviderEntity entity, List<AdditionalEndpoint> requested) {
    if (requested == null) {
      return;
    }
    List<ProviderEntity.AdditionalEndpoint> endpoints =
        requested.stream()
            .map(
                e ->
                    new ProviderEntity.AdditionalEndpoint(
                        e.getEndpoint(),
                        e.getTlsFingerprint() == null || e.getTlsFingerprint().isBlank()
                            ? null
                            : e.getTlsFingerprint()))
            .toList();
    if (endpoints.equals(entity.getAdditionalEndpoints())) {
      return;
    }
    if (!endpoints.isEmpty() && entity.getType() != ProviderType.PROXMOX) {
      throw new IllegalArgumentException("Only Proxmox providers can have additional endpoints");
    }
    for (ProviderEntity.AdditionalEndpoint endpoint : endpoints) {
      validateEndpointFormat(entity.getType(), endpoint.endpoint());
      if (endpoint.tlsFingerprint() != null) {
        HypervisorTls.validate(Map.of(HypervisorTls.FINGERPRINT_KEY, endpoint.tlsFingerprint()));
      }
    }
    entity.setAdditionalEndpoints(endpoints);
    if (!endpoints.isEmpty()) {
      clusterCheck.verify(entity.getEndpoint(), entity.getConnectionCredentials());
    }
  }

  /** Validate endpoint format based on provider type */
  private void validateEndpointFormat(ProviderType type, String endpoint) {
    switch (type) {
      case PROXMOX:
        if (!endpoint.startsWith("https://")) {
          throw new IllegalArgumentException("Proxmox endpoint must be an https:// URL");
        }
        break;
      case LIBVIRT:
        // Libvirt can use SSH connection string or simple hostname
        if (!endpoint.startsWith("ssh://") && !endpoint.startsWith("libvirt://")) {
          throw new IllegalArgumentException(
              "Libvirt endpoint must be SSH connection string or libvirt:// URL");
        }
        break;
      default:
        throw new IllegalArgumentException("Unsupported provider type: " + type);
    }
  }

  /**
   * Applies a partial credential change. A blank value removes a TLS setting; for any other key it
   * means "unchanged", because forms send an empty password when the operator did not retype it.
   */
  private static Map<String, String> mergeCredentials(
      Map<String, String> stored, Map<String, String> changes) {
    Map<String, String> merged = stored == null ? new HashMap<>() : new HashMap<>(stored);
    changes.forEach(
        (key, value) -> {
          if (value != null && !value.isBlank()) {
            merged.put(key, value);
          } else if (HypervisorTls.isSetting(key)) {
            merged.remove(key);
          }
        });
    return merged;
  }

  /** Validate credentials based on provider type */
  private void validateCredentials(ProviderType type, Map<String, String> credentials) {
    if (credentials == null || credentials.isEmpty()) {
      throw new IllegalArgumentException("Credentials are required");
    }

    switch (type) {
      case PROXMOX:
        if (!credentials.containsKey("username") || !credentials.containsKey("password")) {
          throw new IllegalArgumentException("Proxmox requires username and password");
        }
        HypervisorTls.validate(credentials);
        break;
      case LIBVIRT:
        if (!credentials.containsKey("sshPrivateKey")) {
          throw new IllegalArgumentException("Libvirt requires sshPrivateKey");
        }
        break;
      default:
        throw new IllegalArgumentException("Unsupported provider type: " + type);
    }
  }

  /** Map ProviderEntity to Provider API model */
  private Provider mapEntityToApi(ProviderEntity entity) {
    Provider api = new Provider();
    api.setId(entity.getId());
    api.setName(entity.getName());
    api.setType(entity.getType());
    api.setEndpoint(entity.getEndpoint());
    api.setAdditionalEndpoints(
        entity.getAdditionalEndpoints().stream()
            .map(
                e ->
                    new AdditionalEndpoint()
                        .endpoint(e.endpoint())
                        .tlsFingerprint(e.tlsFingerprint()))
            .toList());
    if (entity.getType() == ProviderType.PROXMOX) {
      api.setTlsMode(
          Provider.TlsModeEnum.valueOf(HypervisorTls.modeOf(entity.getCredentials()).name()));
    }
    api.setStatus(ProviderStatus.valueOf(entity.getStatus()));
    api.setCapabilities(mapEntityCapabilitiesToApi(entity.getCapabilities()));
    api.setMetadata(entity.getMetadata());
    api.setCreatedAt(
        entity.getCreatedAt() != null ? entity.getCreatedAt().atOffset(ZoneOffset.UTC) : null);
    api.setUpdatedAt(
        entity.getUpdatedAt() != null ? entity.getUpdatedAt().atOffset(ZoneOffset.UTC) : null);
    return api;
  }

  /** Map entity capabilities to API model */
  private ProviderCapabilities mapEntityCapabilitiesToApi(Map<String, String> entityCapabilities) {
    if (entityCapabilities == null) {
      entityCapabilities = Map.of();
    }

    Integer maxMemoryGb = parseInteger(entityCapabilities.get("maxMemoryGb"));
    if (maxMemoryGb == null) {
      Integer maxMemoryMb = parseInteger(entityCapabilities.get("maxMemoryMb"));
      if (maxMemoryMb != null) {
        maxMemoryGb = maxMemoryMb / 1024;
      }
    }

    return ProviderCapabilities.builder()
        .supportedCpuTypes(parseCsvList(entityCapabilities.get("supportedCpuTypes")))
        .supportedStorageClasses(parseCsvList(entityCapabilities.get("supportedStorageClasses")))
        .supportedNetworkTypes(parseCsvList(entityCapabilities.get("supportedNetworkTypes")))
        .supportedOsTypes(parseCsvList(entityCapabilities.get("supportedOsTypes")))
        .resourceLimits(
            ResourceLimits.builder()
                .maxCpus(parseInteger(entityCapabilities.get("maxCpus")))
                .maxMemoryGb(maxMemoryGb)
                .maxStorageGb(parseInteger(entityCapabilities.get("maxStorageGb")))
                .maxVms(parseInteger(entityCapabilities.get("maxVms")))
                .build())
        .features(new java.util.HashMap<>(entityCapabilities))
        .build();
  }

  private List<String> parseCsvList(String rawValue) {
    if (rawValue == null || rawValue.isBlank()) {
      return List.of();
    }

    String[] splitValues = rawValue.split(",");
    List<String> parsed = new ArrayList<>(splitValues.length);
    for (String value : splitValues) {
      String trimmed = value.trim();
      if (!trimmed.isEmpty()) {
        parsed.add(trimmed);
      }
    }
    return parsed;
  }

  private Integer parseInteger(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException ignored) {
      return null;
    }
  }
}
