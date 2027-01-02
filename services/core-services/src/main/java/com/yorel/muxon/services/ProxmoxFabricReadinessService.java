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

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.providers.network.FabricValidationRequest;
import com.yorel.muxon.providers.proxmox.ProxmoxNetworkProvider;
import com.yorel.muxon.providers.proxmox.ProxmoxReadinessReport;
import jakarta.persistence.EntityNotFoundException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Admin fabric-readiness evaluation for Proxmox fabrics.
 *
 * <p>Loads the fabric and its provider connection details, runs the provider's live readiness
 * evaluation (bridge/SDN/MTU/firewall/address-service/capability checks), and returns the
 * credential-free {@link ProxmoxReadinessReport}. Probe traffic goes straight to the cluster;
 * nothing here mutates provider state.
 */
@Service
public class ProxmoxFabricReadinessService {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxFabricReadinessService.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final long PROBE_TIMEOUT_SECONDS = 90;

  private final FabricNetworksService fabricNetworksService;

  public ProxmoxFabricReadinessService(FabricNetworksService fabricNetworksService) {
    this.fabricNetworksService = fabricNetworksService;
  }

  /**
   * Evaluates readiness for one fabric network.
   *
   * @throws EntityNotFoundException when the datacenter or fabric is unknown, or the fabric does
   *     not belong to the datacenter
   * @throws IllegalArgumentException when the fabric's provider is not a Proxmox cluster
   */
  @Transactional(readOnly = true)
  public ProxmoxReadinessReport checkReadiness(UUID datacenterId, UUID fabricNetworkId) {
    FabricNetworkEntity fabric = fabricInDatacenter(datacenterId, fabricNetworkId);
    ProviderEntity provider = fabric.getNodeCluster().getProvider();
    if (provider.getType() != ProviderType.PROXMOX) {
      throw new IllegalArgumentException(
          "Proxmox readiness is only available for Proxmox fabrics (fabric "
              + fabricNetworkId
              + " uses "
              + provider.getType()
              + ")");
    }
    logger.info(
        "Evaluating Proxmox fabric readiness: fabricNetworkId={}, providerId={}",
        fabricNetworkId,
        provider.getId());
    ProxmoxNetworkProvider network =
        new ProxmoxNetworkProvider(provider.getEndpoint(), provider.getConnectionCredentials());
    Map<String, Object> config = new HashMap<>(parseConfig(fabric.getConfig()));
    // The request of a release that did not manage zones may have asked for it all the same.
    config.computeIfPresent("manageZone", (key, asked) -> fabric.isManagedZone());
    FabricValidationRequest request =
        new FabricValidationRequest(
            provider.getId(),
            fabric.getId(),
            fabric.getType().name(),
            fabric.getRole().name(),
            fabric.getExternalId(),
            config,
            List.of());
    try {
      return network.validateFabricDetailed(request).get(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Proxmox readiness probe interrupted", e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException("Proxmox readiness probe failed", e);
    } catch (TimeoutException e) {
      throw new IllegalStateException(
          "Proxmox readiness probe timed out after " + PROBE_TIMEOUT_SECONDS + "s", e);
    }
  }

  private FabricNetworkEntity fabricInDatacenter(UUID datacenterId, UUID fabricNetworkId) {
    boolean belongs =
        fabricNetworksService.listByDatacenter(datacenterId).stream()
            .anyMatch(fabric -> fabric.getId().equals(fabricNetworkId));
    if (!belongs) {
      throw new EntityNotFoundException(
          "Fabric network not found in datacenter: " + fabricNetworkId);
    }
    return fabricNetworksService.getById(fabricNetworkId);
  }

  static Map<String, Object> parseConfig(String configJson) {
    if (configJson == null || configJson.isBlank()) {
      return Map.of();
    }
    try {
      return MAPPER.readValue(configJson, new TypeReference<Map<String, Object>>() {});
    } catch (RuntimeException e) {
      // Malformed JSON fails closed downstream in the fabric-config codec; never throw here.
      return Map.of("_unparseable", configJson);
    }
  }
}
