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
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides whether an edge appliance NIC can be added without exceeding capacity or duplicating an
 * existing attachment. A {@code REJECT} plan must be honored before any provider write and before
 * the subnet becomes active.
 */
public final class EdgeAttachmentPlanner {

  public record NicSlot(int index, String device) {}

  public record Request(
      String attachmentMode,
      String publicBridge,
      String tenantBridge,
      String vnetName,
      Integer vlan,
      int maxNics,
      int maxSubnets,
      Integer mtu) {
    public Request(
        String attachmentMode,
        String publicBridge,
        String tenantBridge,
        String vnetName,
        Integer vlan,
        int maxNics,
        int maxSubnets) {
      this(attachmentMode, publicBridge, tenantBridge, vnetName, vlan, maxNics, maxSubnets, null);
    }
  }

  public record Plan(String action, int netIndex, String device, String reason) {

    public boolean rejected() {
      return "REJECT".equals(action);
    }
  }

  private static final Pattern MAC =
      Pattern.compile("(?:virtio|e1000|vmxnet3|rtl8139)=([0-9A-Fa-f:]{17})");

  private EdgeAttachmentPlanner() {}

  public static Plan plan(Request request, List<NicSlot> existing) {
    if (request == null) {
      return reject("edge attachment request is required");
    }
    if (request.maxNics() < 1 || request.maxSubnets() < 1) {
      return reject("edge NIC capacity is not configured");
    }
    List<NicSlot> slots = existing == null ? List.of() : existing;
    return switch (request.attachmentMode() == null ? "" : request.attachmentMode()) {
      case "SDN_VNET" -> planEndpoint(request, slots, request.vnetName(), null, false);
      case "TAGGED_NIC" ->
          planEndpoint(request, slots, request.tenantBridge(), request.vlan(), true);
      case "VLAN_TRUNK" -> planTrunk(request, slots);
      default -> reject("attachmentMode must be SDN_VNET, VLAN_TRUNK, or TAGGED_NIC");
    };
  }

  private static Plan planEndpoint(
      Request request, List<NicSlot> slots, String bridge, Integer vlan, boolean tagged) {
    if (bridge == null || bridge.isBlank()) {
      return reject("edge attachment bridge is required");
    }
    if (tagged && (vlan == null || vlan < 1 || vlan > 4094)) {
      return reject("tagged edge NIC requires a VLAN id");
    }
    for (NicSlot slot : slots) {
      if (bridge.equals(bridgeOf(slot.device())) && vlanEquals(vlan, tagOf(slot.device()))) {
        return new Plan("NOOP", slot.index(), slot.device(), "attachment already present");
      }
    }
    return addNic(request, slots, device(bridge, vlan, null));
  }

  private static Plan planTrunk(Request request, List<NicSlot> slots) {
    if (request.tenantBridge() == null || request.tenantBridge().isBlank()) {
      return reject("trunk bridge is required");
    }
    if (request.vlan() == null || request.vlan() < 1 || request.vlan() > 4094) {
      return reject("trunk attachment requires a VLAN id");
    }
    for (NicSlot slot : slots) {
      if (!request.tenantBridge().equals(bridgeOf(slot.device()))) {
        continue;
      }
      List<Integer> trunks = trunksOf(slot.device());
      if (trunks.isEmpty()) {
        continue;
      }
      if (trunks.contains(request.vlan())) {
        return new Plan("NOOP", slot.index(), slot.device(), "vlan already on trunk");
      }
      if (trunks.size() >= request.maxSubnets()) {
        return reject("edge subnet capacity exceeded");
      }
      List<Integer> updated = new ArrayList<>(trunks);
      updated.add(request.vlan());
      updated.sort(Comparator.naturalOrder());
      String device = withTrunks(slot.device(), updated);
      return new Plan("UPDATE", slot.index(), device, "add vlan to existing trunk");
    }
    return addNic(request, slots, device(request.tenantBridge(), null, List.of(request.vlan())));
  }

  private static Plan addNic(Request request, List<NicSlot> slots, String device) {
    if (countTenant(request, slots) >= request.maxSubnets()) {
      return reject("edge subnet capacity exceeded");
    }
    int next = nextIndex(slots);
    if (next >= request.maxNics()) {
      return reject("edge NIC capacity exceeded");
    }
    String sized = request.mtu() == null ? device : device + ",mtu=" + request.mtu();
    return new Plan("ADD", next, sized, "attach tenant NIC");
  }

  private static int countTenant(Request request, List<NicSlot> slots) {
    int count = 0;
    for (NicSlot slot : slots) {
      if (slot.index() == 0 || uplink(request, slot)) {
        continue;
      }
      count++;
    }
    return count;
  }

  private static boolean uplink(Request request, NicSlot slot) {
    return request.publicBridge() != null
        && request.publicBridge().equals(bridgeOf(slot.device()))
        && tagOf(slot.device()) == null
        && trunksOf(slot.device()).isEmpty();
  }

  /** Index 0 stays the management NIC. */
  private static int nextIndex(List<NicSlot> slots) {
    Set<Integer> used = new TreeSet<>();
    for (NicSlot slot : slots) {
      used.add(slot.index());
    }
    for (int index = 1; index < 32; index++) {
      if (!used.contains(index)) {
        return index;
      }
    }
    return 32;
  }

  private static String device(String bridge, Integer vlan, List<Integer> trunks) {
    StringBuilder device = new StringBuilder("virtio,bridge=").append(bridge);
    if (vlan != null) {
      device.append(",tag=").append(vlan);
    }
    if (trunks != null && !trunks.isEmpty()) {
      device.append(",trunks=");
      for (int i = 0; i < trunks.size(); i++) {
        if (i > 0) {
          device.append(';');
        }
        device.append(trunks.get(i));
      }
    }
    device.append(",firewall=1");
    return device.toString();
  }

  /**
   * Undoes an attachment. {@code REMOVE} drops the NIC; {@code UPDATE} takes one VLAN off a trunk
   * that still carries others.
   */
  public static Plan planDetach(String bridge, Integer vlan, List<NicSlot> existing) {
    for (NicSlot slot : existing) {
      if (slot.index() == 0 || !bridge.equals(bridgeOf(slot.device()))) {
        continue;
      }
      List<Integer> trunks = trunksOf(slot.device());
      if (vlan != null && trunks.contains(vlan)) {
        List<Integer> updated = new ArrayList<>(trunks);
        updated.remove(vlan);
        return updated.isEmpty()
            ? new Plan("REMOVE", slot.index(), slot.device(), "last VLAN on the trunk")
            : new Plan("UPDATE", slot.index(), withTrunks(slot.device(), updated), "drop VLAN");
      }
      if (trunks.isEmpty() && vlanEquals(vlan, tagOf(slot.device()))) {
        return new Plan("REMOVE", slot.index(), slot.device(), "drop tenant NIC");
      }
    }
    return new Plan("NOOP", -1, "", "not attached");
  }

  /** MAC address of an attached NIC, or null while the hypervisor has not assigned one. */
  public static String macOf(String device) {
    Matcher matcher = MAC.matcher(device == null ? "" : device);
    return matcher.find() ? matcher.group(1) : null;
  }

  /** Changes only the VLAN list. The MAC and the other options stay, so the NIC is not replaced. */
  private static String withTrunks(String device, List<Integer> trunks) {
    String list = String.join(";", trunks.stream().map(String::valueOf).toList());
    return device.replaceFirst("trunks=[0-9;]*", "trunks=" + list);
  }

  static String bridgeOf(String device) {
    return field(device, "bridge=");
  }

  static Integer tagOf(String device) {
    String tag = field(device, "tag=");
    if (tag == null) {
      return null;
    }
    return Integer.valueOf(tag);
  }

  static List<Integer> trunksOf(String device) {
    String trunks = field(device, "trunks=");
    if (trunks == null || trunks.isBlank()) {
      return List.of();
    }
    List<Integer> values = new ArrayList<>();
    for (String part : trunks.split(";")) {
      if (!part.isBlank()) {
        values.add(Integer.valueOf(part));
      }
    }
    return values;
  }

  private static String field(String device, String key) {
    if (device == null) {
      return null;
    }
    for (String part : device.split(",")) {
      if (part.startsWith(key)) {
        return part.substring(key.length());
      }
    }
    return null;
  }

  private static boolean vlanEquals(Integer expected, Integer actual) {
    if (expected == null) {
      return actual == null;
    }
    return expected.equals(actual);
  }

  private static Plan reject(String reason) {
    return new Plan("REJECT", -1, "", reason);
  }
}
