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
import java.util.Arrays;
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

  /**
   * An SDN zone.
   *
   * @param peers the addresses of the nodes, for a VXLAN zone
   */
  public record SdnZone(String zone, String type, List<String> peers, Integer mtu) {
    public SdnZone {
      peers = peers == null ? List.of() : List.copyOf(peers);
    }
  }

  /** Desired state for an SDN VNet; {@code alias} carries the Muxon ownership comment. */
  public record SdnVnetSpec(String vnet, String zone, Integer tag, String alias) {}

  /**
   * Desired state for an SDN subnet.
   *
   * @param dhcpRanges entries from {@link ProxmoxDhcpRanges}; sent as repeated {@code dhcp-range}
   * @param dnsServer resolver advertised by DHCP; Proxmox accepts one, as {@code dhcp-dns-server}
   */
  public record SdnSubnetSpec(
      String subnet,
      String vnet,
      String gateway,
      List<String> dhcpRanges,
      String dnsServer,
      Boolean snat) {}

  /**
   * A listed SDN subnet row. {@code id} is the PVE section id ({@code <zone>-<network>-<mask>},
   * used for update and delete paths); {@code subnet} is the CIDR. Option fields are null when the
   * list endpoint omits them (unknown, not empty).
   */
  public record SdnSubnet(
      String id,
      String subnet,
      String vnet,
      String gateway,
      List<String> dhcpRanges,
      String dnsServer,
      Boolean snat) {}

  /** A listed SDN VNet row; {@code alias} carries the Muxon ownership comment, if any. */
  public record SdnVnet(String vnet, String zone, Integer tag, String alias) {}

  /** Returns the zone as configured, applied or not, or null when it does not exist. */
  public SdnZone getZone(String zone) {
    requireNonBlank(zone, "zone");
    for (JsonNode row : listRows("/cluster/sdn/zones")) {
      if (zone.equals(row.path("zone").asText())) {
        String mtu = blankToNull(row.path("mtu").asText(null));
        String peers = row.path("peers").asText("");
        return new SdnZone(
            zone,
            blankToNull(row.path("type").asText(null)),
            Arrays.stream(peers.split("[,;\\s]+")).filter(peer -> !peer.isBlank()).toList(),
            mtu == null ? null : Integer.valueOf(mtu));
      }
    }
    return null;
  }

  /** Creates a zone. Fails when one with this name exists, because it is someone else's. */
  public void createZone(SdnZone zone) {
    requireNonBlank(zone.zone(), "zone");
    requireNonBlank(zone.type(), "zone type");
    Map<String, String> params = new LinkedHashMap<>();
    params.put("zone", zone.zone());
    params.put("type", zone.type());
    params.putAll(zoneOptions(zone));
    client.postForm("/cluster/sdn/zones", params);
  }

  /** Changes the peers and the MTU of a zone that the caller owns. */
  public void updateZone(SdnZone zone) {
    requireNonBlank(zone.zone(), "zone");
    client.putForm(
        "/cluster/sdn/zones/" + ProxmoxApiClient.encodeSegment(zone.zone()), zoneOptions(zone));
  }

  /** Deletes a zone that the caller owns. Succeeds when it is gone already. */
  public void deleteZone(String zone) {
    requireNonBlank(zone, "zone");
    try {
      client.delete("/cluster/sdn/zones/" + ProxmoxApiClient.encodeSegment(zone));
    } catch (ProxmoxApiException e) {
      if (!e.isAbsent()) {
        throw e;
      }
    }
  }

  private static Map<String, String> zoneOptions(SdnZone zone) {
    Map<String, String> params = new LinkedHashMap<>();
    if (!zone.peers().isEmpty()) {
      params.put("peers", String.join(",", zone.peers()));
    }
    if (zone.mtu() != null) {
      params.put("mtu", String.valueOf(zone.mtu()));
    }
    return params;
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
    putSingle(params, "type", "subnet");
    putSingle(params, "gateway", spec.gateway());
    if (spec.dhcpRanges() != null && !spec.dhcpRanges().isEmpty()) {
      params.put("dhcp-range", List.copyOf(spec.dhcpRanges()));
    }
    putSingle(params, "dhcp-dns-server", spec.dnsServer());
    putSingle(params, "snat", spec.snat() == null ? null : (spec.snat() ? "1" : "0"));
    try {
      client.postFormMulti(subnetsPath(spec.vnet()), params);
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

  /** Lists the SDN subnets of an existing VNet, including those that are not applied yet. */
  public List<SdnSubnet> listSubnets(String vnet) {
    requireNonBlank(vnet, "vnet");
    List<SdnSubnet> subnets = new ArrayList<>();
    for (JsonNode row : listRows(subnetsPath(vnet))) {
      subnets.add(
          new SdnSubnet(
              row.path("subnet").asText(null),
              blankToNull(row.path("cidr").asText(null)),
              vnet,
              blankToNull(row.path("gateway").asText(null)),
              dhcpRanges(row),
              blankToNull(row.path("dhcp-dns-server").asText(null)),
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
    requireNonBlank(spec.vnet(), "subnet vnet");
    Map<String, List<String>> params = new LinkedHashMap<>();
    putSingle(params, "gateway", spec.gateway());
    if (spec.dhcpRanges() != null && !spec.dhcpRanges().isEmpty()) {
      params.put("dhcp-range", List.copyOf(spec.dhcpRanges()));
    }
    putSingle(params, "dhcp-dns-server", spec.dnsServer());
    putSingle(params, "snat", spec.snat() == null ? null : (spec.snat() ? "1" : "0"));
    client.putFormMulti(
        subnetsPath(spec.vnet()) + "/" + ProxmoxApiClient.encodeSegment(subnetId), params);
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
      if (!e.isAbsent()) {
        throw e;
      }
    }
  }

  /**
   * Deletes an SDN subnet by its PVE section id (as returned by {@link #ensureSubnet}). Absent
   * subnets succeed (idempotent retry).
   */
  public void deleteSubnet(String vnet, String subnetId) {
    requireNonBlank(vnet, "vnet");
    requireNonBlank(subnetId, "subnet id");
    try {
      client.delete(subnetsPath(vnet) + "/" + ProxmoxApiClient.encodeSegment(subnetId));
    } catch (ProxmoxApiException e) {
      if (!e.isAbsent()) {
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
    for (SdnSubnet subnet : listSubnets(vnet)) {
      if (cidr.equals(subnet.subnet())) {
        return subnet.id();
      }
    }
    return null;
  }

  /** Proxmox keeps the subnets of each VNet below that VNet. */
  private static String subnetsPath(String vnet) {
    return "/cluster/sdn/vnets/" + ProxmoxApiClient.encodeSegment(vnet) + "/subnets";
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

  private static List<String> dhcpRanges(JsonNode row) {
    JsonNode node = row.path("dhcp-range");
    if (!node.isArray()) {
      return null;
    }
    List<String> ranges = new ArrayList<>();
    node.forEach(
        range ->
            ranges.add(
                ProxmoxDhcpRanges.entry(
                    range.path("start-address").asText(""), range.path("end-address").asText(""))));
    return List.copyOf(ranges);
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
