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
package com.yorel.muxon.worker.executors;

import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.proxmox.ProxmoxNicRenderer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Ordered NIC intents from a VM spec, resolved only after a node is selected.
 *
 * <p>Any unresolved or node-incompatible subnet aborts the whole list, so the caller never sends a
 * partial create.
 */
public final class VmNicPlanner {

  /** One requested NIC, in spec order. {@code subnetId} null is an explicit legacy NIC. */
  public record NicIntent(UUID subnetId, List<UUID> securityGroupIds) {
    public NicIntent {
      securityGroupIds = securityGroupIds == null ? List.of() : List.copyOf(securityGroupIds);
    }
  }

  /** Rendered device plus the security groups that belong on that NIC. */
  public record NicPayload(int index, String net, List<UUID> securityGroupIds) {
    public NicPayload {
      securityGroupIds = securityGroupIds == null ? List.of() : List.copyOf(securityGroupIds);
    }
  }

  private VmNicPlanner() {}

  /**
   * NICs from {@code spec.network.nics}, in array order. When that array is absent, a VM-level
   * subnet id becomes the single NIC. No subnet at all means a legacy (no-subnet) create.
   */
  public static List<NicIntent> readIntents(JsonNode spec, UUID vmSubnetId) {
    JsonNode nics = spec == null ? null : spec.path("network").path("nics");
    if (nics != null && nics.isArray() && !nics.isEmpty()) {
      List<NicIntent> intents = new ArrayList<>();
      for (JsonNode nic : nics) {
        intents.add(new NicIntent(uuidOrNull(nic.path("subnetId")), groupIds(nic)));
      }
      return List.copyOf(intents);
    }
    if (vmSubnetId != null) {
      return List.of(new NicIntent(vmSubnetId, List.of()));
    }
    return List.of();
  }

  /** Selected node must belong to the fabric when the fabric lists members. */
  public static void requireCompatibleNode(String selectedNode, List<String> eligibleNodes) {
    if (selectedNode == null || selectedNode.isBlank()) {
      throw new IllegalStateException(
          "NIC resolution requires a selected node before the VM is created");
    }
    if (eligibleNodes == null || eligibleNodes.isEmpty()) {
      return;
    }
    if (!eligibleNodes.contains(selectedNode)) {
      throw new IllegalStateException(
          "selected node '"
              + selectedNode
              + "' is not a member of the subnet fabric; VM create was not sent");
    }
  }

  /**
   * Resolves every intent. A failure from {@code resolveSubnet} or a node check aborts before a
   * later NIC is resolved.
   */
  public static List<ResolvedNicAttachment> resolveAll(
      List<NicIntent> intents,
      String selectedNode,
      Function<UUID, List<String>> eligibleNodes,
      Function<UUID, ResolvedNicAttachment> resolveSubnet) {
    List<ResolvedNicAttachment> resolved = new ArrayList<>();
    for (NicIntent intent : intents) {
      if (intent.subnetId() == null) {
        resolved.add(ResolvedNicAttachment.bridge("vmbr0"));
        continue;
      }
      requireCompatibleNode(
          selectedNode, eligibleNodes == null ? List.of() : eligibleNodes.apply(intent.subnetId()));
      ResolvedNicAttachment attachment = resolveSubnet.apply(intent.subnetId());
      if (attachment == null) {
        throw new IllegalStateException(
            "subnet " + intent.subnetId() + " has no resolved NIC; VM create was not sent");
      }
      resolved.add(withPolicies(attachment, intent.securityGroupIds()));
    }
    return List.copyOf(resolved);
  }

  /** Copies policy ids onto the attachment so a serialized payload keeps NIC order and groups. */
  public static ResolvedNicAttachment withPolicies(
      ResolvedNicAttachment nic, List<UUID> securityGroupIds) {
    Map<String, String> metadata = new LinkedHashMap<>();
    if (nic.providerMetadata() != null) {
      metadata.putAll(nic.providerMetadata());
    }
    if (securityGroupIds != null && !securityGroupIds.isEmpty()) {
      metadata.put("securityGroupIds", join(securityGroupIds));
    }
    return new ResolvedNicAttachment(
        nic.attachmentType(),
        nic.networkName(),
        nic.bridgeName(),
        nic.vlanTag(),
        nic.model(),
        nic.macAddress(),
        nic.firewallEnabled(),
        nic.rateLimitMbps(),
        nic.mtu(),
        metadata);
  }

  public static List<NicPayload> payloads(List<ResolvedNicAttachment> nics) {
    List<NicPayload> payloads = new ArrayList<>();
    for (int i = 0; i < nics.size(); i++) {
      ResolvedNicAttachment nic = nics.get(i);
      payloads.add(new NicPayload(i, ProxmoxNicRenderer.render(nic), parseGroups(nic)));
    }
    return List.copyOf(payloads);
  }

  private static List<UUID> parseGroups(ResolvedNicAttachment nic) {
    String raw = nic.providerMetadata().get("securityGroupIds");
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    List<UUID> ids = new ArrayList<>();
    for (String part : raw.split(",")) {
      if (!part.isBlank()) {
        ids.add(UUID.fromString(part.trim()));
      }
    }
    return List.copyOf(ids);
  }

  private static String join(List<UUID> ids) {
    StringBuilder joined = new StringBuilder();
    for (UUID id : ids) {
      if (!joined.isEmpty()) {
        joined.append(',');
      }
      joined.append(id);
    }
    return joined.toString();
  }

  private static UUID uuidOrNull(JsonNode node) {
    if (node == null || node.isNull() || node.isMissingNode() || !node.isString()) {
      return null;
    }
    String text = node.stringValue();
    if (text == null || text.isBlank()) {
      return null;
    }
    return UUID.fromString(text);
  }

  private static List<UUID> groupIds(JsonNode nic) {
    JsonNode groups = nic.path("securityGroupIds");
    if (!groups.isArray()) {
      return List.of();
    }
    List<UUID> ids = new ArrayList<>();
    for (JsonNode group : groups) {
      UUID id = uuidOrNull(group);
      if (id != null) {
        ids.add(id);
      }
    }
    return List.copyOf(ids);
  }
}
