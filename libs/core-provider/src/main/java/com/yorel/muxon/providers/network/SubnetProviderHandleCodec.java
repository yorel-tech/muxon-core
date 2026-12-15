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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Versioned codec for {@code subnet.provider_handle} (Proxmox segments).
 *
 * <p>The handle is a compact JSON object identifying the provider resource (VNet or bridge+VLAN)
 * plus a SHA-256 ownership digest binding every identity field. Decoders reject unknown major
 * versions, tampered fields (digest mismatch), and handles owned by a different provider — so a
 * stale or cross-provider handle can never drive mutations on the wrong cluster.
 */
public final class SubnetProviderHandleCodec {

  public static final int SUPPORTED_VERSION = 1;

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private SubnetProviderHandleCodec() {}

  /** Versioned provider handle stored in {@code subnet.provider_handle}. */
  public record SubnetProviderHandle(
      int v,
      UUID providerId,
      String mode,
      String zone,
      String vnet,
      String subnet,
      String bridge,
      Integer vlan,
      UUID subnetId,
      String digest) {}

  /** Encode a handle for a newly provisioned segment. */
  public static String encode(
      UUID providerId,
      String mode,
      String zone,
      String vnet,
      String subnetName,
      String bridge,
      Integer vlan) {
    return encode(providerId, mode, zone, vnet, subnetName, bridge, vlan, null);
  }

  /**
   * Encode a handle bound to its Muxon subnet. Deletion verifies the live VNet alias against this
   * id, so a handle can never drive mutations for a different subnet even under a VNet name
   * collision.
   */
  public static String encode(
      UUID providerId,
      String mode,
      String zone,
      String vnet,
      String subnetName,
      String bridge,
      Integer vlan,
      UUID subnetId) {
    if (providerId == null) {
      throw new FabricConfigException("providerId", "provider handle requires a provider id");
    }
    if (mode == null || mode.isBlank()) {
      throw new FabricConfigException("mode", "provider handle requires a realization mode");
    }
    String digest = computeDigest(providerId, mode, zone, vnet, subnetName, bridge, vlan, subnetId);
    ObjectNode root = MAPPER.createObjectNode();
    root.put("v", SUPPORTED_VERSION);
    root.put("providerId", providerId.toString());
    root.put("mode", mode);
    if (zone != null) {
      root.put("zone", zone);
    }
    if (vnet != null) {
      root.put("vnet", vnet);
    }
    if (subnetName != null) {
      root.put("subnet", subnetName);
    }
    if (bridge != null) {
      root.put("bridge", bridge);
    }
    if (vlan != null) {
      root.put("vlan", vlan);
    }
    if (subnetId != null) {
      root.put("subnetId", subnetId.toString());
    }
    root.put("digest", digest);
    try {
      return MAPPER.writeValueAsString(root);
    } catch (Exception e) {
      throw new IllegalStateException("Failed to encode subnet provider handle", e);
    }
  }

  /**
   * Decode and verify a stored handle.
   *
   * @param expectedProviderId provider the handle must belong to
   * @throws FabricConfigException on malformed JSON, unknown version, digest mismatch, or provider
   *     mismatch
   */
  public static SubnetProviderHandle decode(String json, UUID expectedProviderId) {
    if (json == null || json.isBlank()) {
      throw new FabricConfigException("providerHandle", "subnet has no provider handle");
    }
    final JsonNode root;
    try {
      root = MAPPER.readTree(json);
    } catch (Exception e) {
      throw new FabricConfigException("providerHandle", "provider handle is not valid JSON");
    }
    if (!root.isObject()) {
      throw new FabricConfigException("providerHandle", "provider handle must be a JSON object");
    }
    int version = root.path("v").asInt(-1);
    if (version != SUPPORTED_VERSION) {
      throw new FabricConfigException(
          "v",
          "unsupported provider handle version " + version + "; expected " + SUPPORTED_VERSION);
    }
    UUID providerId = parseUuid(root, "providerId");
    String mode = text(root, "mode");
    String zone = text(root, "zone");
    String vnet = text(root, "vnet");
    String subnetName = text(root, "subnet");
    String bridge = text(root, "bridge");
    Integer vlan = root.path("vlan").isNumber() ? root.path("vlan").asInt() : null;
    UUID subnetId = parseOptionalUuid(root, "subnetId");
    String digest = text(root, "digest");
    if (providerId == null || mode == null || digest == null) {
      throw new FabricConfigException(
          "providerHandle", "provider handle is missing required fields");
    }
    String expectedDigest =
        computeDigest(providerId, mode, zone, vnet, subnetName, bridge, vlan, subnetId);
    if (!expectedDigest.equals(digest)) {
      throw new FabricConfigException(
          "digest",
          "provider handle integrity check failed: handle was modified outside Muxon; "
              + "reconcile the subnet instead of reusing this handle");
    }
    if (expectedProviderId != null && !expectedProviderId.equals(providerId)) {
      throw new FabricConfigException(
          "providerId",
          "provider handle belongs to provider "
              + providerId
              + " but was resolved for provider "
              + expectedProviderId);
    }
    return new SubnetProviderHandle(
        version, providerId, mode, zone, vnet, subnetName, bridge, vlan, subnetId, digest);
  }

  private static String computeDigest(
      UUID providerId,
      String mode,
      String zone,
      String vnet,
      String subnet,
      String bridge,
      Integer vlan,
      UUID subnetId) {
    try {
      // The subnetId suffix is conditional so handles encoded before the binding existed
      // still verify.
      String canonical =
          "muxon-subnet-handle|v1|"
              + providerId
              + "|"
              + mode
              + "|"
              + zone
              + "|"
              + vnet
              + "|"
              + subnet
              + "|"
              + bridge
              + "|"
              + vlan
              + (subnetId == null ? "" : "|sid=" + subnetId);
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(sha.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException("Failed to compute provider handle digest", e);
    }
  }

  private static UUID parseOptionalUuid(JsonNode root, String field) {
    String value = text(root, field);
    if (value == null) {
      return null;
    }
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      throw new FabricConfigException(field, "provider handle field '" + field + "' is not a UUID");
    }
  }

  private static UUID parseUuid(JsonNode root, String field) {
    String value = text(root, field);
    if (value == null) {
      return null;
    }
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      throw new FabricConfigException(field, "provider handle field '" + field + "' is not a UUID");
    }
  }

  private static String text(JsonNode root, String field) {
    JsonNode node = root.path(field);
    if (node.isMissingNode() || node.isNull() || !node.isTextual()) {
      return null;
    }
    return node.asText();
  }
}
