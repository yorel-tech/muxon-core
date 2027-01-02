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
package com.yorel.muxon.providers.network;

import java.util.List;

/**
 * Validated view of {@code fabric_network.config} for Proxmox realization.
 *
 * <p>Two explicit modes: {@code SDN} (cluster-scoped Proxmox SDN zone) and {@code BRIDGE_VLAN}
 * (operator-provisioned VLAN-aware bridge + Muxon-allocated tag). Parse with {@link
 * FabricNetworkConfigCodec}; never hand-roll JSON handling at call sites.
 */
public sealed interface FabricNetworkConfig
    permits FabricNetworkConfig.Sdn, FabricNetworkConfig.BridgeVlan {

  int SUPPORTED_SCHEMA_VERSION = 1;

  String realizationMode();

  String addressService();

  Integer mtu();

  /**
   * SDN mode: Muxon owns per-subnet VNets/subnets inside a zone.
   *
   * @param zoneId may be null for a managed zone that has no name yet
   * @param manageZone whether Muxon creates the zone itself
   */
  record Sdn(
      String zoneId,
      String zoneType,
      String underlayBridge,
      Integer mtu,
      String addressService,
      boolean manageZone)
      implements FabricNetworkConfig {
    @Override
    public String realizationMode() {
      return "SDN";
    }
  }

  /** Bridge/VLAN mode: one allocated 802.1Q tag on a pre-provisioned trunk bridge. */
  record BridgeVlan(
      String bridge,
      String bridgeType,
      VlanPool vlanPool,
      List<Integer> excludedVlans,
      Integer mtu,
      String addressService)
      implements FabricNetworkConfig {
    public BridgeVlan {
      excludedVlans = excludedVlans == null ? List.of() : List.copyOf(excludedVlans);
    }

    @Override
    public String realizationMode() {
      return "BRIDGE_VLAN";
    }
  }

  /** Inclusive VLAN allocation range; tags 1 and 4095 are never usable. */
  record VlanPool(int start, int end) {}
}
