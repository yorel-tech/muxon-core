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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.providers.proxmox.ProxmoxReadinessReport;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Exercises the readiness service without Spring or HTTP: a stubbed {@link FabricNetworksService}
 * supplies entities, and the unreachable-endpoint case proves fail-closed behavior plus
 * credential-free output.
 */
class ProxmoxFabricReadinessServiceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private FabricNetworkEntity fabric(
      UUID fabricId, ProviderEntity provider, String config, String externalId) {
    NodeClusterEntity cluster = new NodeClusterEntity();
    cluster.setProvider(provider);
    FabricNetworkEntity fabric = new FabricNetworkEntity();
    fabric.setId(fabricId);
    fabric.setNodeCluster(cluster);
    fabric.setType(FabricNetworkType.VXLAN);
    fabric.setRole(FabricNetworkRole.TENANT_OVERLAY);
    fabric.setExternalId(externalId);
    fabric.setConfig(config);
    return fabric;
  }

  private ProviderEntity provider(ProviderType type, String endpoint, Map<String, String> creds) {
    ProviderEntity provider = new ProviderEntity(UUID.randomUUID(), "pve");
    provider.setType(type);
    provider.setEndpoint(endpoint);
    provider.setCredentials(creds);
    return provider;
  }

  private ProxmoxFabricReadinessService service(FabricNetworkEntity fabric, UUID datacenterId) {
    FabricNetworksService fabrics =
        new FabricNetworksService() {
          @Override
          public List<FabricNetworkEntity> listByDatacenter(UUID datacenter) {
            return datacenter.equals(datacenterId) ? List.of(fabric) : List.of();
          }

          @Override
          public FabricNetworkEntity getById(UUID fabricNetworkId) {
            return fabric;
          }
        };
    return new ProxmoxFabricReadinessService(fabrics);
  }

  @Test
  void rejectsNonProxmoxFabricsBeforeAnyProbe() {
    UUID datacenterId = UUID.randomUUID();
    UUID fabricId = UUID.randomUUID();
    ProviderEntity libvirt = provider(ProviderType.LIBVIRT, "libvirt://host", Map.of("k", "v"));
    FabricNetworkEntity fabric = fabric(fabricId, libvirt, null, null);

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> service(fabric, datacenterId).checkReadiness(datacenterId, fabricId));
    assertTrue(thrown.getMessage().contains("LIBVIRT"));
  }

  @Test
  void rejectsFabricsOutsideTheDatacenter() {
    UUID datacenterId = UUID.randomUUID();
    UUID fabricId = UUID.randomUUID();
    ProviderEntity proxmox =
        provider(ProviderType.PROXMOX, "https://pve:8006", Map.of("apiToken", "t"));
    FabricNetworkEntity fabric = fabric(fabricId, proxmox, null, null);

    assertThrows(
        EntityNotFoundException.class,
        () -> service(fabric, datacenterId).checkReadiness(UUID.randomUUID(), fabricId));
  }

  @Test
  void unreachableClusterFailsClosedWithCredentialFreeReport() throws Exception {
    UUID datacenterId = UUID.randomUUID();
    UUID fabricId = UUID.randomUUID();
    ProviderEntity proxmox =
        provider(
            ProviderType.PROXMOX,
            "https://127.0.0.1:1",
            Map.of("apiToken", "s3cret-token-value"));
    FabricNetworkEntity fabric = fabric(fabricId, proxmox, null, null);

    ProxmoxReadinessReport report =
        service(fabric, datacenterId).checkReadiness(datacenterId, fabricId);

    assertFalse(report.usable());
    assertFalse(report.errors().isEmpty());
    String json = MAPPER.writeValueAsString(report);
    assertFalse(json.contains("s3cret-token-value"));
    assertTrue(json.contains("\"usable\":false"));
    assertTrue(json.contains("\"nodes\":[]"));
  }

  @Test
  void parseConfigHandlesBlankAndMalformedJson() {
    assertEquals(Map.of(), ProxmoxFabricReadinessService.parseConfig(null));
    assertEquals(Map.of(), ProxmoxFabricReadinessService.parseConfig("  "));
    assertEquals(
        "BRIDGE_VLAN",
        ProxmoxFabricReadinessService.parseConfig(
                "{\"schemaVersion\":1,\"realizationMode\":\"BRIDGE_VLAN\"}")
            .get("realizationMode"));
    // Malformed JSON never throws here; the codec fails closed downstream.
    assertFalse(
        ProxmoxFabricReadinessService.parseConfig("{nope").isEmpty());
  }
}
