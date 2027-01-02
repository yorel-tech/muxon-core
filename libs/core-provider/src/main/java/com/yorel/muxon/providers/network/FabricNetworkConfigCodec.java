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

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Versioned codec for {@code fabric_network.config} (Proxmox realization).
 *
 * <p>Rejects unknown schema versions, unsupported modes, invalid VLAN pools, unsafe MTUs, and EVPN
 * (Enterprise-only) with field-aware {@link FabricConfigException}s. Muxon validates but never
 * creates the zone/base bridge — those stay operator-owned.
 */
public final class FabricNetworkConfigCodec {

  /** VXLAN encapsulation overhead; tenant MTU = underlay MTU − this value. */
  public static final int VXLAN_OVERHEAD_BYTES = 50;

  /** Minimum acceptable tenant MTU; smaller values indicate an unsafe underlay MTU. */
  public static final int MIN_TENANT_MTU = 1350;

  private static final List<String> SDN_ZONE_TYPES = List.of("simple", "vlan", "vxlan");
  private static final List<String> BRIDGE_TYPES = List.of("LINUX", "OVS");
  private static final List<String> ADDRESS_SERVICES =
      List.of("PROXMOX_DHCP", "EDGE_DHCP", "EXTERNAL", "NONE");

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private FabricNetworkConfigCodec() {}

  /** Parse and validate a fabric config JSON document. */
  public static FabricNetworkConfig parse(String json) {
    if (json == null || json.isBlank()) {
      throw new FabricConfigException("config", "fabric config must be a JSON object");
    }
    final JsonNode root;
    try {
      root = MAPPER.readTree(json);
    } catch (Exception e) {
      throw new FabricConfigException("config", "fabric config is not valid JSON");
    }
    if (!root.isObject()) {
      throw new FabricConfigException("config", "fabric config must be a JSON object");
    }
    int schemaVersion = root.path("schemaVersion").asInt(-1);
    if (schemaVersion != FabricNetworkConfig.SUPPORTED_SCHEMA_VERSION) {
      throw new FabricConfigException(
          "schemaVersion",
          "unsupported fabric config schemaVersion "
              + schemaVersion
              + "; expected "
              + FabricNetworkConfig.SUPPORTED_SCHEMA_VERSION);
    }
    String mode = text(root, "realizationMode");
    if (mode == null) {
      throw new FabricConfigException(
          "realizationMode", "realizationMode is required: SDN or BRIDGE_VLAN");
    }
    return switch (mode.toUpperCase()) {
      case "SDN" -> parseSdn((ObjectNode) root);
      case "BRIDGE_VLAN" -> parseBridgeVlan((ObjectNode) root);
      default ->
          throw new FabricConfigException(
              "realizationMode",
              "unsupported realizationMode '" + mode + "': expected SDN or BRIDGE_VLAN");
    };
  }

  /** Serialize a validated config back to canonical JSON. */
  public static String serialize(FabricNetworkConfig config) {
    ObjectNode root = MAPPER.createObjectNode();
    root.put("schemaVersion", FabricNetworkConfig.SUPPORTED_SCHEMA_VERSION);
    root.put("realizationMode", config.realizationMode());
    if (config instanceof FabricNetworkConfig.Sdn sdn) {
      root.put("zoneId", sdn.zoneId());
      root.put("zoneType", sdn.zoneType());
      root.put("underlayBridge", sdn.underlayBridge());
      if (sdn.mtu() != null) {
        root.put("mtu", sdn.mtu());
      }
      root.put("addressService", sdn.addressService());
      root.put("manageZone", sdn.manageZone());
    } else if (config instanceof FabricNetworkConfig.BridgeVlan vlan) {
      root.put("bridge", vlan.bridge());
      root.put("bridgeType", vlan.bridgeType());
      ObjectNode pool = MAPPER.createObjectNode();
      pool.put("start", vlan.vlanPool().start());
      pool.put("end", vlan.vlanPool().end());
      root.set("vlanPool", pool);
      if (!vlan.excludedVlans().isEmpty()) {
        ArrayNode excluded = MAPPER.createArrayNode();
        vlan.excludedVlans().forEach(excluded::add);
        root.set("excludedVlans", excluded);
      }
      if (vlan.mtu() != null) {
        root.put("mtu", vlan.mtu());
      }
      root.put("addressService", vlan.addressService());
    }
    try {
      return MAPPER.writeValueAsString(root);
    } catch (Exception e) {
      throw new IllegalStateException("Failed to serialize fabric config", e);
    }
  }

  private static FabricNetworkConfig.Sdn parseSdn(ObjectNode root) {
    boolean manageZone = root.path("manageZone").asBoolean(false);
    String zoneId = text(root, "zoneId");
    if (!manageZone && (zoneId == null || zoneId.isBlank())) {
      throw new FabricConfigException("zoneId", "SDN mode requires zoneId of the Proxmox SDN zone");
    }
    String zoneType = text(root, "zoneType");
    if (zoneType == null) {
      throw new FabricConfigException(
          "zoneType", "SDN mode requires zoneType: simple, vlan, or vxlan");
    }
    String normalizedZone = zoneType.toLowerCase();
    if ("evpn".equals(normalizedZone)) {
      throw new FabricConfigException(
          "zoneType",
          "EVPN zones require Enterprise BGP control-plane support and are not available in OSS");
    }
    if (!SDN_ZONE_TYPES.contains(normalizedZone)) {
      throw new FabricConfigException(
          "zoneType",
          "unsupported SDN zoneType '" + zoneType + "': expected simple, vlan, or vxlan");
    }
    String underlay = text(root, "underlayBridge");
    if (underlay == null || underlay.isBlank()) {
      throw new FabricConfigException(
          "underlayBridge", "SDN mode requires underlayBridge carrying zone traffic");
    }
    Integer mtu = optionalMtu(root);
    if ("vxlan".equals(normalizedZone)
        && mtu != null
        && mtu - VXLAN_OVERHEAD_BYTES < MIN_TENANT_MTU) {
      throw new FabricConfigException(
          "mtu",
          "underlay MTU "
              + mtu
              + " is unsafe for VXLAN: tenant MTU would be "
              + (mtu - VXLAN_OVERHEAD_BYTES)
              + ", below minimum "
              + MIN_TENANT_MTU);
    }
    boolean simple = "simple".equals(normalizedZone);
    String addressService = optionalAddressService(root, simple ? "PROXMOX_DHCP" : "NONE");
    if (!simple && "PROXMOX_DHCP".equals(addressService)) {
      throw new FabricConfigException(
          "addressService",
          "Proxmox serves DHCP only in simple SDN zones, not in "
              + normalizedZone
              + " zones; use EXTERNAL or NONE");
    }
    return new FabricNetworkConfig.Sdn(
        zoneId, normalizedZone, underlay, mtu, addressService, manageZone);
  }

  private static FabricNetworkConfig.BridgeVlan parseBridgeVlan(ObjectNode root) {
    String bridge = text(root, "bridge");
    if (bridge == null || bridge.isBlank()) {
      throw new FabricConfigException(
          "bridge", "BRIDGE_VLAN mode requires bridge: pre-provisioned VLAN-aware bridge");
    }
    String bridgeType = text(root, "bridgeType");
    String normalizedBridge = bridgeType == null ? "LINUX" : bridgeType.toUpperCase();
    if (!BRIDGE_TYPES.contains(normalizedBridge)) {
      throw new FabricConfigException(
          "bridgeType", "unsupported bridgeType '" + bridgeType + "': expected LINUX or OVS");
    }
    JsonNode pool = root.path("vlanPool");
    if (!pool.isObject()) {
      throw new FabricConfigException(
          "vlanPool", "BRIDGE_VLAN mode requires vlanPool with start/end tags");
    }
    int start = pool.path("start").asInt(-1);
    int end = pool.path("end").asInt(-1);
    if (start < 2 || end > 4094 || start > end) {
      throw new FabricConfigException(
          "vlanPool",
          "vlanPool must satisfy 2 <= start <= end <= 4094 (tags 1 and 4095 are reserved); got "
              + start
              + "-"
              + end);
    }
    List<Integer> excluded = new ArrayList<>();
    JsonNode excludedNode = root.path("excludedVlans");
    if (excludedNode.isArray()) {
      for (JsonNode tag : excludedNode) {
        int value = tag.asInt(-1);
        if (value < 2 || value > 4094) {
          throw new FabricConfigException(
              "excludedVlans", "excluded VLAN tags must be within 2-4094; got " + value);
        }
        excluded.add(value);
      }
    }
    Integer mtu = optionalMtu(root);
    String addressService = optionalAddressService(root, "EDGE_DHCP");
    return new FabricNetworkConfig.BridgeVlan(
        bridge,
        normalizedBridge,
        new FabricNetworkConfig.VlanPool(start, end),
        excluded,
        mtu,
        addressService);
  }

  private static Integer optionalMtu(ObjectNode root) {
    JsonNode mtu = root.path("mtu");
    if (mtu.isMissingNode() || mtu.isNull()) {
      return null;
    }
    int value = mtu.asInt(-1);
    if (value < 576 || value > 9000) {
      throw new FabricConfigException("mtu", "mtu must be within 576-9000; got " + value);
    }
    return value;
  }

  private static String optionalAddressService(ObjectNode root, String defaultValue) {
    String service = text(root, "addressService");
    if (service == null) {
      return defaultValue;
    }
    String normalized = service.toUpperCase();
    if (!ADDRESS_SERVICES.contains(normalized)) {
      throw new FabricConfigException(
          "addressService",
          "unsupported addressService '" + service + "': expected one of " + ADDRESS_SERVICES);
    }
    return normalized;
  }

  private static String text(JsonNode root, String field) {
    JsonNode node = root.path(field);
    if (node.isMissingNode() || node.isNull() || !node.isTextual()) {
      return null;
    }
    return node.asText();
  }
}
