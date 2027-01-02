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
package com.yorel.muxon.services.plugin;

import com.yorel.muxon.api.enums.CatalogContributionStatus;
import com.yorel.muxon.db.model.PluginCatalogContributionEntity;
import com.yorel.muxon.db.repository.PluginCatalogContributionRepository;
import com.yorel.muxon.grpc.plugin.v1.CatalogContributionServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.DeprovisionCatalogItemRequest;
import com.yorel.muxon.grpc.plugin.v1.DeprovisionCatalogItemResponse;
import com.yorel.muxon.grpc.plugin.v1.ProvisionCatalogItemRequest;
import com.yorel.muxon.grpc.plugin.v1.ProvisionCatalogItemResponse;
import com.yorel.muxon.grpc.plugin.v1.ValidateConfigRequest;
import com.yorel.muxon.grpc.plugin.v1.ValidateConfigResponse;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginConnections.Context;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Handles provisioning flows for plugin-contributed catalog items.
 *
 * <p>Validation is delegated to the plugin via {@code
 * CatalogContributionService.ValidateCatalogConfig} before {@code ProvisionCatalogItem} is called.
 * Status updates from the plugin (PROVISIONING → ACTIVE | FAILED) are handled by {@code
 * CatalogEntityEventConsumer}.
 */
@Service
public class CatalogContributionProvisioningService {

  private static final Logger log =
      LoggerFactory.getLogger(CatalogContributionProvisioningService.class);

  @Autowired private PluginCatalogContributionRepository catalogContributionRepository;
  @Autowired private PluginConnections connections;

  @Value("${muxon.plugins.timeouts.status-query-seconds:10}")
  private int validateSeconds;

  @Value("${muxon.plugins.timeouts.catalog-provision-seconds:120}")
  private int provisionSeconds;

  /**
   * Validates configuration and triggers provisioning of a plugin-contributed catalog item.
   *
   * @param catalogItemId the ID of the plugin_catalog_contributions row
   * @param serviceInstanceId the platform-assigned service instance ID
   * @param configJson tenant-supplied configuration JSON
   */
  @Transactional
  public void provision(UUID catalogItemId, UUID serviceInstanceId, String configJson) {
    PluginCatalogContributionEntity contribution =
        catalogContributionRepository
            .findById(catalogItemId)
            .orElseThrow(
                () -> new IllegalArgumentException("Catalog item not found: " + catalogItemId));

    if (contribution.getStatus() != CatalogContributionStatus.ACTIVE) {
      throw new IllegalStateException("Catalog item " + contribution.getName() + " is not ACTIVE");
    }

    PluginConnections.Target plugin = PluginService.target(contribution.getPlugin());
    // The same ID when it is tried again, so that the plugin does not make a second one.
    Context context = new Context(null, serviceInstanceId.toString());
    ValidateConfigResponse validation =
        connections.call(
            plugin,
            Kind.RESOURCES,
            Duration.ofSeconds(validateSeconds),
            context,
            (channel, deadline) ->
                CatalogContributionServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .validateCatalogConfig(
                        ValidateConfigRequest.newBuilder()
                            .setCatalogItemName(contribution.getName())
                            .setConfigJson(configJson)
                            .build()));
    if (!validation.getValid()) {
      throw new PluginValidationException(
          "Plugin validation failed for catalog item "
              + contribution.getName()
              + ": "
              + validation.getErrorsList().stream()
                  .map(e -> e.getField() + " " + e.getMessage())
                  .collect(Collectors.joining(", ")));
    }

    ProvisionCatalogItemResponse response =
        connections.call(
            plugin,
            Kind.RESOURCES,
            Duration.ofSeconds(provisionSeconds),
            context,
            (channel, deadline) ->
                CatalogContributionServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .provisionCatalogItem(
                        ProvisionCatalogItemRequest.newBuilder()
                            .setServiceInstanceId(serviceInstanceId.toString())
                            .setCatalogItemName(contribution.getName())
                            .setConfigJson(configJson)
                            .build()));
    if (!response.getAccepted()) {
      throw new PluginRegistrationException(
          "The plugin refused the catalog item %s: %s"
              .formatted(contribution.getName(), response.getError().getMessage()));
    }

    log.info(
        "Catalog item provisioning accepted: {} serviceInstanceId={}",
        contribution.getName(),
        serviceInstanceId);
  }

  /** Triggers deprovisioning of a plugin-contributed service instance. */
  @Transactional
  public void deprovision(UUID catalogItemId, UUID serviceInstanceId, String externalId) {
    PluginCatalogContributionEntity contribution =
        catalogContributionRepository
            .findById(catalogItemId)
            .orElseThrow(
                () -> new IllegalArgumentException("Catalog item not found: " + catalogItemId));

    DeprovisionCatalogItemResponse response =
        connections.call(
            PluginService.target(contribution.getPlugin()),
            Kind.RESOURCES,
            Duration.ofSeconds(provisionSeconds),
            new Context(null, serviceInstanceId.toString()),
            (channel, deadline) ->
                CatalogContributionServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .deprovisionCatalogItem(
                        DeprovisionCatalogItemRequest.newBuilder()
                            .setServiceInstanceId(serviceInstanceId.toString())
                            .setExternalId(externalId == null ? "" : externalId)
                            .build()));
    if (!response.getAccepted()) {
      throw new PluginRegistrationException(
          "The plugin refused to remove the catalog item %s: %s"
              .formatted(contribution.getName(), response.getError().getMessage()));
    }

    log.info(
        "Catalog item deprovision triggered: {} serviceInstanceId={}",
        contribution.getName(),
        serviceInstanceId);
  }

  /** Returns all ACTIVE catalog contributions visible in the platform catalog. */
  public List<PluginCatalogContributionEntity> listActiveCatalogContributions() {
    return catalogContributionRepository.findByStatus(CatalogContributionStatus.ACTIVE);
  }
}
