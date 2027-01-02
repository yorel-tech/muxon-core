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
package com.yorel.muxon.scale;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The SDN, the firewall and the network cards of {@link FakePveCluster}. Like Proxmox, it keeps the
 * configuration apart from what the nodes run, until someone applies it.
 */
public final class FakePveNetwork {

  private final Map<String, String> bridgeAddresses = new ConcurrentHashMap<>();
  private final List<String> nodes = new ArrayList<>();
  private final Set<String> offline = ConcurrentHashMap.newKeySet();
  private final Set<String> missingRights = ConcurrentHashMap.newKeySet();
  private final Map<String, Map<String, Object>> zones = new TreeMap<>();
  private final Map<String, Map<String, Object>> vnets = new TreeMap<>();
  private final List<Map<String, Object>> rules = new ArrayList<>();
  private Map<String, Map<String, Object>> runningZones = Map.of();
  private Map<String, Map<String, Object>> runningVnets = Map.of();
  private int applies;

  FakePveNetwork(List<String> names) {
    names.forEach(this::addNode);
  }

  /** Adds a node with the address 192.168.0.N on vmbr0. */
  public synchronized void addNode(String name) {
    nodes.add(name);
    bridgeAddresses.put(name, "192.168.0." + nodes.size());
  }

  public synchronized void removeNode(String name) {
    nodes.remove(name);
  }

  public synchronized List<String> nodes() {
    return List.copyOf(nodes);
  }

  public boolean isOnline(String node) {
    return !offline.contains(node);
  }

  public void setOnline(String node, boolean online) {
    if (online) {
      offline.remove(node);
    } else {
      offline.add(node);
    }
  }

  /** Gives the bridge vmbr0 of the node this address, or none for null. */
  public void setBridgeAddress(String node, String address) {
    if (address == null) {
      bridgeAddresses.remove(node);
    } else {
      bridgeAddresses.put(node, address);
    }
  }

  public void takeRight(String privilege) {
    missingRights.add(privilege);
  }

  public void giveRight(String privilege) {
    missingRights.remove(privilege);
  }

  /** Adds a zone as an administrator does, without applying it. */
  public synchronized void addZone(String name, String type) {
    zones.put(name, new HashMap<>(Map.of("zone", name, "type", type)));
  }

  /** The zones that the nodes run. */
  public synchronized Map<String, Map<String, Object>> runningZones() {
    return Map.copyOf(runningZones);
  }

  public synchronized Map<String, Map<String, Object>> configuredZones() {
    return Map.copyOf(zones);
  }

  public synchronized List<Map<String, Object>> firewallRules() {
    return List.copyOf(rules);
  }

  public synchronized void addFirewallRule(String comment) {
    rules.add(new HashMap<>(Map.of("comment", comment, "type", "in", "action", "ACCEPT")));
  }

  public synchronized int applies() {
    return applies;
  }

  synchronized FakePveCluster.Answer answer(
      String method, String path, Map<String, String> form, Supplier<String> task) {
    String[] parts = path.split("/");
    String last = parts[parts.length - 1];
    if (path.equals("/access/permissions")) {
      Map<String, Object> rights = new HashMap<>();
      for (String right :
          List.of(
              "Sys.Audit",
              "Sys.Modify",
              "SDN.Audit",
              "SDN.Allocate",
              "VM.Config.Network",
              "VM.Config.Options")) {
        if (!missingRights.contains(right)) {
          rights.put(right, 1);
        }
      }
      return ok(Map.of("/", rights));
    }
    if (path.matches("/nodes/[^/]+/network")) {
      return ok(List.of(bridge(parts[2])));
    }
    if (path.matches("/nodes/[^/]+/sdn/zones")) {
      return ok(
          runningZones.keySet().stream()
              .map(zone -> Map.of("zone", zone, "status", "available"))
              .toList());
    }
    if (path.matches("/nodes/[^/]+/sdn/zones/[^/]+/content")) {
      return ok(
          runningVnets.values().stream()
              .filter(vnet -> parts[5].equals(vnet.get("zone")))
              .map(vnet -> Map.of("vnet", vnet.get("vnet"), "status", "available"))
              .toList());
    }
    if (path.equals("/cluster/firewall/options")) {
      return ok(Map.of("enable", 1));
    }
    if (path.startsWith("/cluster/firewall/rules")) {
      return firewall(method, parts.length > 4 ? Integer.parseInt(parts[4]) : -1, form);
    }
    if (path.equals("/cluster/sdn") && method.equals("PUT")) {
      applies++;
      runningZones = new TreeMap<>(zones);
      runningVnets = new TreeMap<>(vnets);
      return ok(task.get());
    }
    if (path.startsWith("/cluster/sdn/zones")) {
      boolean used = vnets.values().stream().anyMatch(vnet -> last.equals(vnet.get("zone")));
      if (method.equals("DELETE") && used) {
        return new FakePveCluster.Answer(500, null, "zone " + last + " is used");
      }
      return objects(zones, "zone", method, parts.length > 4 ? parts[4] : null, form);
    }
    if (path.startsWith("/cluster/sdn/vnets") && !path.contains("/subnets")) {
      return objects(vnets, "vnet", method, parts.length > 4 ? parts[4] : null, form);
    }
    if (path.endsWith("/subnets")) {
      return ok(List.of());
    }
    return new FakePveCluster.Answer(501, null);
  }

  private Map<String, Object> bridge(String node) {
    Map<String, Object> bridge = new HashMap<>();
    bridge.put("iface", "vmbr0");
    bridge.put("type", "bridge");
    bridge.put("active", 1);
    if (bridgeAddresses.containsKey(node)) {
      bridge.put("address", bridgeAddresses.get(node));
      bridge.put("netmask", "23");
    }
    return bridge;
  }

  private static FakePveCluster.Answer objects(
      Map<String, Map<String, Object>> objects,
      String key,
      String method,
      String name,
      Map<String, String> form) {
    switch (method) {
      case "GET":
        return ok(List.copyOf(objects.values()));
      case "POST":
        if (objects.containsKey(form.get(key))) {
          return new FakePveCluster.Answer(500, null, form.get(key) + " already exists");
        }
        objects.put(form.get(key), new HashMap<>(form));
        return ok(null);
      case "PUT":
        Map<String, Object> changed = new HashMap<>(objects.get(name));
        changed.putAll(form);
        objects.put(name, changed);
        return ok(null);
      default:
        objects.remove(name);
        return ok(null);
    }
  }

  private FakePveCluster.Answer firewall(String method, int position, Map<String, String> form) {
    switch (method) {
      case "GET":
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
          Map<String, Object> row = new HashMap<>(rules.get(i));
          row.put("pos", i);
          rows.add(row);
        }
        return ok(rows);
      case "POST":
        rules.addFirst(new HashMap<>(form));
        return ok(null);
      case "PUT":
        rules.set(position, new HashMap<>(form));
        return ok(null);
      default:
        rules.remove(position);
        return ok(null);
    }
  }

  private static FakePveCluster.Answer ok(Object data) {
    return new FakePveCluster.Answer(200, data);
  }
}
