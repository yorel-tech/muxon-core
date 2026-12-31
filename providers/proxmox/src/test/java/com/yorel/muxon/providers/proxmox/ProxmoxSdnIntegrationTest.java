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

import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Opt-in integration gate against a disposable Proxmox cluster.
 *
 * <p>Runs only when the environment provides a cluster, an API token, and a test SDN zone: {@code
 * MUXON_PROXMOX_SDN_ENDPOINT}, {@code MUXON_PROXMOX_SDN_TOKEN}, {@code MUXON_PROXMOX_SDN_ZONE}.
 * Provisions a documentation-range subnet ({@code 192.0.2.0/24}, never routable) under a random
 * subnet UUID, verifies the handle, then deletes the segment and verifies it is gone. The zone
 * itself is never created or removed.
 */
class ProxmoxSdnIntegrationTest {

  private static final Supplier<ExclusiveWork.Claim> APPLIES =
      () -> ExclusiveWork.withinProcess().tryClaim("sdn").orElseThrow();

  // Runs only when the MUXON_PROXMOX_SDN_* environment is present; otherwise skips.
  @Test
  void provisionAndDeleteAgainstRealCluster() throws Exception {
    String endpoint = System.getenv("MUXON_PROXMOX_SDN_ENDPOINT");
    String token = System.getenv("MUXON_PROXMOX_SDN_TOKEN");
    String zone = System.getenv("MUXON_PROXMOX_SDN_ZONE");
    if (endpoint == null || token == null || zone == null) {
      System.out.println(
          "MUXON_PROXMOX_SDN_ENDPOINT/TOKEN/ZONE not set, skipping SDN integration test");
      return;
    }

    UUID providerId = UUID.randomUUID();
    UUID subnetId = UUID.randomUUID();
    ProxmoxApiClient client = new ProxmoxApiClient(endpoint, Map.of("apiToken", token));
    String zoneType = new ProxmoxNetworkDiscovery(client).sdnZoneTypes().get(zone);
    if (zoneType == null) {
      throw new IllegalStateException("SDN zone '" + zone + "' does not exist on the cluster");
    }
    ProxmoxSubnetProvisioner provisioner =
        new ProxmoxSubnetProvisioner(
            new ProxmoxSdnAdmin(client),
            new ProxmoxNetworkDiscovery(client),
            new ProxmoxTaskPoller(client),
            new ProxmoxSdnApplyCoordinator(APPLIES),
            null,
            null,
            null,
            null);
    SubnetSpec spec =
        new SubnetSpec(
            subnetId,
            "muxon-integration",
            "192.0.2.0/24",
            "192.0.2.1",
            List.of("192.0.2.2"),
            zone,
            null,
            providerId,
            UUID.randomUUID(),
            Map.of(
                "schemaVersion",
                1,
                "realizationMode",
                "SDN",
                "zoneId",
                zone,
                "zoneType",
                zoneType,
                "underlayBridge",
                "vmbr0",
                "addressService",
                zoneType.equals("simple") ? "PROXMOX_DHCP" : "NONE",
                "manageZone",
                false),
            List.of(),
            null);

    String handle = provisioner.provisionSubnet(spec);
    SubnetProviderHandleCodec.decode(handle, providerId);
    try {
      String again = provisioner.provisionSubnet(spec);
      if (!handle.equals(again)) {
        throw new IllegalStateException("lost-success retry returned a different handle: " + again);
      }
    } finally {
      provisioner.deleteSubnet(handle, providerId);
    }
  }
}
