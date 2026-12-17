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

/** Provider-declared networking capabilities used for fail-closed orchestration decisions. */
public record NetworkCapabilities(
    boolean sdnSupported,
    boolean bridgeVlanSupported,
    boolean firewallSupported,
    boolean vxlanSupported,
    boolean edgeServicesSupported,
    List<String> supportedZoneTypes,
    List<String> supportedBridgeTypes,
    List<String> addressServiceModes) {

  public NetworkCapabilities {
    supportedZoneTypes = supportedZoneTypes == null ? List.of() : List.copyOf(supportedZoneTypes);
    supportedBridgeTypes =
        supportedBridgeTypes == null ? List.of() : List.copyOf(supportedBridgeTypes);
    addressServiceModes =
        addressServiceModes == null ? List.of() : List.copyOf(addressServiceModes);
  }

  /** Capabilities for providers with no networking support (stubs fail closed). */
  public static NetworkCapabilities none() {
    return new NetworkCapabilities(
        false, false, false, false, false, List.of(), List.of(), List.of());
  }

  /** Whether the provider can realize the requested fabric mode at all. */
  public boolean supportsMode(String realizationMode) {
    if (realizationMode == null) {
      return false;
    }
    return switch (realizationMode.toUpperCase()) {
      case "SDN" -> sdnSupported;
      case "BRIDGE_VLAN" -> bridgeVlanSupported;
      default -> false;
    };
  }
}
