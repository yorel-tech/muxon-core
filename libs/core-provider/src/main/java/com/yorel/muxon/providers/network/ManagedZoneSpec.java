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

import java.util.Map;
import java.util.UUID;

/**
 * A VXLAN zone that Muxon creates for a provider network.
 *
 * @param underlayMtu the largest MTU to assume for the underlay, or null for what the nodes report
 * @param claimed whether Muxon has begun to create this zone before. A zone with this name is a
 *     conflict otherwise.
 * @param zoneMtu the MTU that the zone was created with, or null
 * @param knownPeers the address of each node as last seen, for nodes that are offline now
 */
public record ManagedZoneSpec(
    UUID fabricNetworkId,
    String zoneId,
    String underlayBridge,
    Integer underlayMtu,
    boolean claimed,
    Integer zoneMtu,
    Map<String, String> knownPeers) {

  public ManagedZoneSpec {
    if (fabricNetworkId == null || zoneId == null || zoneId.isBlank()) {
      throw new IllegalArgumentException("a managed zone needs a provider network and a name");
    }
    knownPeers = knownPeers == null ? Map.of() : Map.copyOf(knownPeers);
  }
}
