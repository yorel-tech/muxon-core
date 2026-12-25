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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Typed view of {@code network_edge_node.capabilities}.
 *
 * <p>{@code advertisementMode}, {@code upstreamNextHop} and {@code upstreamOnLinkCidr} are optional
 * and describe the public uplink. The other fields are the ones {@link EdgeNodeReadiness} requires.
 */
public record EdgeNodeCapabilities(
    String providerVmId,
    String providerNode,
    String agentIdentity,
    String publicBridge,
    String attachmentMode,
    int maxNics,
    int maxSubnets,
    String managementEndpoint,
    String advertisementMode,
    String upstreamNextHop,
    String upstreamOnLinkCidr) {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  public static EdgeNodeCapabilities parse(String json) {
    JsonNode root;
    try {
      root = MAPPER.readTree(json == null ? "" : json);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("edge capabilities are not valid JSON");
    }
    if (root == null || !root.isObject()) {
      throw new IllegalArgumentException("edge capabilities must be a JSON object");
    }
    String mode = text(root, "advertisementMode");
    return new EdgeNodeCapabilities(
        text(root, "providerVmId"),
        text(root, "providerNode"),
        text(root, "agentIdentity"),
        text(root, "publicBridge"),
        text(root, "attachmentMode"),
        root.path("maxNics").asInt(0),
        root.path("maxSubnets").asInt(0),
        text(root, "managementEndpoint"),
        mode == null ? "ON_LINK" : mode,
        text(root, "upstreamNextHop"),
        text(root, "upstreamOnLinkCidr"));
  }

  private static String text(JsonNode root, String field) {
    JsonNode node = root.get(field);
    return node == null || !node.isString() || node.stringValue().isBlank()
        ? null
        : node.stringValue();
  }
}
