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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Proxmox SDN administration for EVPN/VXLAN and VLAN zones.
 *
 * <p>All {@code ensure*} operations are idempotent: they list first, create only when absent, and
 * tolerate an {@code already exists} race from a concurrent writer by re-listing. Ownership of
 * Muxon-managed objects is recorded in the {@code alias/comment} field and digested by {@code
 * SubnetProviderHandleCodec}; this class never interprets that comment.
 *
 * <p>Wire format follows the PVE 8 {@code /cluster/sdn/*} API; real-cluster conformance is pinned
 * by the integration gate, not by these unit tests.
 */
public final class ProxmoxSdnAdmin {

  private final ProxmoxApiClient client;

  public ProxmoxSdnAdmin(ProxmoxApiClient client) {
    if (client == null) {
      throw new IllegalArgumentException("ProxmoxApiClient is required");
    }
    this.client = client;
  }

  /** Desired state for an SDN zone (e.g. evpn production zone, vlan lab zone). */
  public record SdnZoneSpec(String zone, String type, String bridge, Integer mtu) {}

  /** Desired state for an SDN VNet; {@code alias} carries the Muxon ownership comment. */
  public record SdnVnetSpec(String vnet, String zone, Integer tag, String alias) {}

  /**
   * Desired state for an SDN subnet.
   *
   * @param dhcpRanges entries in {@code start-end} form; sent as repeated {@code dhcp-range} params
   * @param dnsServers resolver addresses advertised for the subnet; sent as {@code dns}
   */
  public record SdnSubnetSpec(
      String subnet,
      String vnet,
      String gateway,
      List<String> dhcpRanges,
      List<String> dnsServers,
      Boolean snat) {}

  /**
   * A listed SDN subnet row. {@code id} is the raw PVE section id (used for delete paths); {@code
   * subnet} is the CIDR parsed back out of that id, or null when the id has an unexpected shape.
   * Option fields are null when the list endpoint omits them (unknown, not empty).
   */
  public record SdnSubnet(
      String id,
      String subnet,
      String vnet,
      String gateway,
      List<String> dhcpRanges,
      List<String> dnsServers,
      Boolean snat) {}

  /** A listed SDN VNet row; {@code alias} carries the Muxon ownership comment, if any. */
  public record SdnVnet(String vnet, String zone, Integer tag, String alias) {}

  /** Ensures the zone exists; returns {@code true} when it was created by this call. */
  public boolean ensureZone(SdnZoneSpec spec) {
    requireNonBlank(spec.zone(), "zone");
    requireNonBlank(spec.type(), "zone type");
    for (JsonNode row : listRows("/cluster/sdn/zones")) {
      if (spec.zone().equals(row.path("zone").asText())) {
        return false;
      }
    }
    Map<String, String> params = new LinkedHashMap<>();
    params.put("zone", spec.zone());
    params.put("type", spec.type());
    params.put("bridge", spec.bridge());
    params.put("mtu", spec.mtu() == null ? null : String.valueOf(spec.mtu()));
    try {
      client.postForm("/cluster/sdn/zones", params);
    } catch (ProxmoxApiException e) {
      if (!e.isAlreadyExists()) {
        throw e;
      }
    }
    return true;
  }

  /**
   * Creates the VNet without listing first. Tolerates an {@code already exists} race; the caller
   * must re-read and prove ownership afterwards when adoption is possible.
   */
  public void createVnet(SdnVnetSpec spec) {
    requireNonBlank(spec.vnet(), "vnet");
    requireNonBlank(spec.zone(), "vnet zone");
    Map<String, String> params = new LinkedHashMap<>();
    params.put("vnet", spec.vnet());
    params.put("zone", spec.zone());
    params.put("tag", spec.tag() == null ? null : String.valueOf(spec.tag()));
    params.put("alias", spec.alias());
    try {
      client.postForm("/cluster/sdn/vnets", params);
    } catch (ProxmoxApiException e) {
      if (!e.isAlreadyExists()) {
        throw e;
      }
    }
  }

  /** Ensures the VNet exists; returns {@code true} when it was created by this call. */
  public boolean ensureVnet(SdnVnetSpec spec) {
    requireNonBlank(spec.vnet(), "vnet");
    requireNonBlank(spec.zone(), "vnet zone");
    for (JsonNode row : listRows("/cluster/sdn/vnets")) {
      if (spec.vnet().equals(row.path("vnet").asText())) {
        return false;
      }
    }
    Map<String, String> params = new LinkedHashMap<>();
    params.put("vnet", spec.vnet());
    params.put("zone", spec.zone());
    params.put("tag", spec.tag() == null ? null : String.valueOf(spec.tag()));
    params.put("alias", spec.alias());
    try {
      client.postForm("/cluster/sdn/vnets", params);
    } catch (ProxmoxApiException e) {
      if (!e.isAlreadyExists()) {
        throw e;
      }
    }
    return true;
  }

  /**
   * Creates the subnet without listing first. Tolerates an {@code already exists} race; the caller
   * must re-read afterwards. Returns nothing — the PVE section id is derived on re-list.
   */
  public void createSubnet(SdnSubnetSpec spec) {
    requireNonBlank(spec.subnet(), "subnet cidr");
    requireNonBlank(spec.vnet(), "subnet vnet");
    Map<String, List<String>> params = new LinkedHashMap<>();
    putSingle(params, "subnet", spec.subnet());
    putSingle(params, "vnet", spec.vnet());
    putSingle(params, "gateway", spec.gateway());
    if (spec.dhcpRanges() != null && !spec.dhcpRanges().isEmpty()) {
      params.put("dhcp-range", List.copyOf(spec.dhcpRanges()));
    }
    if (spec.dnsServers() != null && !spec.dnsServers().isEmpty()) {
      params.put("dns", List.of(String.join(",", spec.dnsServers())));
    }
    putSingle(params, "snat", spec.snat() == null ? null : (spec.snat() ? "1" : "0"));
    try {
      client.postFormMulti("/cluster/sdn/subnets", params);
    } catch (ProxmoxApiException e) {
      if (!e.isAlreadyExists()) {
        throw e;
      }
    }
  }

  /**
   * Ensures the subnet exists on the VNet and returns its PVE section id. Matching is by {@code
   * (vnet, cidr)} against the list endpoint; the PVE section-id format is never constructed
   * locally.
   */
  public String ensureSubnet(SdnSubnetSpec spec) {
    requireNonBlank(spec.subnet(), "subnet cidr");
    requireNonBlank(spec.vnet(), "subnet vnet");
    String existing = findSubnetId(spec.vnet(), spec.subnet());
    if (existing != null) {
      return existing;
    }
    createSubnet(spec);
    String created = findSubnetId(spec.vnet(), spec.subnet());
    if (created == null) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR,
          -1,
          "Proxmox SDN subnet create reported success but subnet is absent on re-list");
    }
    return created;
  }

  /** Lists SDN subnets as typed rows, parsing CIDRs out of PVE section ids. */
  public List<SdnSubnet> listSubnets() {
    List<SdnSubnet> subnets = new ArrayList<>();
    for (JsonNode row : listRows("/cluster/sdn/subnets")) {
      String id = row.path("subnet").asText(null);
      String vnet = row.path("vnet").asText(null);
      subnets.add(
          new SdnSubnet(
              id,
              parseCidrFromId(id, vnet),
              vnet,
              blankToNull(row.path("gateway").asText(null)),
              stringList(row, "dhcp-range"),
              csvList(row, "dns"),
              booleanFrom01(blankToNull(row.path("snat").asText(null)))));
    }
    return List.copyOf(subnets);
  }

  /** Lists SDN VNets as typed rows (alias carries the ownership comment, if any). */
  public List<SdnVnet> listVnets() {
    List<SdnVnet> vnets = new ArrayList<>();
    for (JsonNode row : listRows("/cluster/sdn/vnets")) {
      String tag = blankToNull(row.path("tag").asText(null));
      Integer tagValue = null;
      if (tag != null) {
        try {
          tagValue = Integer.valueOf(tag);
        } catch (NumberFormatException ignored) {
          // Leave unknown; drift comparison treats it as unconverged and updates.
        }
      }
      vnets.add(
          new SdnVnet(
              row.path("vnet").asText(null),
              blankToNull(row.path("zone").asText(null)),
              tagValue,
              blankToNull(row.path("alias").asText(null))));
    }
    return List.copyOf(vnets);
  }

  /** Returns the VNet row, or null when absent. */
  public SdnVnet getVnet(String vnet) {
    requireNonBlank(vnet, "vnet");
    for (SdnVnet row : listVnets()) {
      if (vnet.equals(row.vnet())) {
        return row;
      }
    }
    return null;
  }

  /**
   * Updates zone/tag/alias on an existing VNet. Callers must prove ownership first via {@link
   * ProxmoxSubnetOwnership#requireOwned} — this method performs no adoption check.
   */
  public void updateVnet(SdnVnetSpec spec) {
    requireNonBlank(spec.vnet(), "vnet");
    requireNonBlank(spec.zone(), "vnet zone");
    Map<String, String> params = new LinkedHashMap<>();
    params.put("zone", spec.zone());
    params.put("tag", spec.tag() == null ? null : String.valueOf(spec.tag()));
    params.put("alias", spec.alias());
    client.putForm("/cluster/sdn/vnets/" + ProxmoxApiClient.encodeSegment(spec.vnet()), params);
  }

  /**
   * Updates gateway/DHCP/DNS/SNAT on an existing SDN subnet section. Callers must prove ownership
   * of the parent VNet first.
   */
  public void updateSubnet(String subnetId, SdnSubnetSpec spec) {
    requireNonBlank(subnetId, "subnet id");
    Map<String, List<String>> params = new LinkedHashMap<>();
    putSingle(params, "gateway", spec.gateway());
    if (spec.dhcpRanges() != null && !spec.dhcpRanges().isEmpty()) {
      params.put("dhcp-range", List.copyOf(spec.dhcpRanges()));
    }
    if (spec.dnsServers() != null && !spec.dnsServers().isEmpty()) {
      params.put("dns", List.of(String.join(",", spec.dnsServers())));
    }
    putSingle(params, "snat", spec.snat() == null ? null : (spec.snat() ? "1" : "0"));
    client.putFormMulti("/cluster/sdn/subnets/" + ProxmoxApiClient.encodeSegment(subnetId), params);
  }

  /**
   * Deletes a VNet by name. Absent VNets succeed (idempotent retry); ownership must be proven by
   * the caller before invoking.
   */
  public void deleteVnet(String vnet) {
    requireNonBlank(vnet, "vnet");
    try {
      client.delete("/cluster/sdn/vnets/" + ProxmoxApiClient.encodeSegment(vnet));
    } catch (ProxmoxApiException e) {
      if (e.kind() != ProxmoxApiException.Kind.NOT_FOUND) {
        throw e;
      }
    }
  }

  /**
   * Deletes an SDN subnet by its PVE section id (as returned by {@link #ensureSubnet}). Absent
   * subnets succeed (idempotent retry).
   */
  public void deleteSubnet(String subnetId) {
    requireNonBlank(subnetId, "subnet id");
    try {
      client.delete("/cluster/sdn/subnets/" + ProxmoxApiClient.encodeSegment(subnetId));
    } catch (ProxmoxApiException e) {
      if (e.kind() != ProxmoxApiException.Kind.NOT_FOUND) {
        throw e;
      }
    }
  }

  /**
   * Applies pending SDN configuration cluster-wide ({@code PUT /cluster/sdn}) and returns the task
   * UPID for {@link ProxmoxTaskPoller}.
   */
  public String applySdn() {
    JsonNode data = client.putForm("/cluster/sdn", Map.of());
    String upid = data.isTextual() ? data.asText() : null;
    if (upid == null || upid.isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox SDN apply returned no task UPID");
    }
    return upid;
  }

  private String findSubnetId(String vnet, String cidr) {
    for (SdnSubnet subnet : listSubnets()) {
      if (vnet.equals(subnet.vnet()) && cidr.equals(subnet.subnet())) {
        return subnet.id();
      }
    }
    return null;
  }

  /**
   * PVE names SDN subnet sections {@code <vnet>-<cidr with / as ->}; strips the known vnet prefix
   * (exact, so dashes inside vnet names are safe) and restores the mask separator.
   */
  static String parseCidrFromId(String id, String vnet) {
    if (id == null || vnet == null || vnet.isBlank()) {
      return null;
    }
    String prefix = vnet + "-";
    if (!id.startsWith(prefix)) {
      return null;
    }
    String dashed = id.substring(prefix.length());
    int maskAt = dashed.lastIndexOf('-');
    if (maskAt <= 0 || maskAt == dashed.length() - 1) {
      return null;
    }
    return dashed.substring(0, maskAt) + "/" + dashed.substring(maskAt + 1);
  }

  private List<JsonNode> listRows(String path) {
    JsonNode data = client.get(path);
    List<JsonNode> rows = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(rows::add);
    }
    return rows;
  }

  private static void putSingle(Map<String, List<String>> params, String key, String value) {
    if (value != null) {
      params.put(key, List.of(value));
    }
  }

  private static void requireNonBlank(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("SDN " + field + " is required");
    }
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static List<String> stringList(JsonNode row, String field) {
    JsonNode node = row.path(field);
    if (node.isMissingNode() || node.isNull()) {
      return null;
    }
    if (node.isArray()) {
      List<String> values = new ArrayList<>();
      node.forEach(
          item -> {
            if (item.isTextual() && !item.asText().isBlank()) {
              values.add(item.asText());
            }
          });
      return values.isEmpty() ? null : List.copyOf(values);
    }
    if (node.isTextual() && !node.asText().isBlank()) {
      return List.of(node.asText());
    }
    return null;
  }

  private static List<String> csvList(JsonNode row, String field) {
    JsonNode node = row.path(field);
    if (!node.isTextual() || node.asText().isBlank()) {
      return null;
    }
    List<String> values = new ArrayList<>();
    for (String part : node.asText().split(",")) {
      if (!part.isBlank()) {
        values.add(part.trim());
      }
    }
    return values.isEmpty() ? null : List.copyOf(values);
  }

  private static Boolean booleanFrom01(String value) {
    if ("1".equals(value)) {
      return Boolean.TRUE;
    }
    if ("0".equals(value)) {
      return Boolean.FALSE;
    }
    return null;
  }
}
