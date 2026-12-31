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

import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeUsage;
import com.yorel.muxon.providers.usage.StorageUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Reads nodes, storage and guests of a whole Proxmox cluster from {@code /cluster/resources}. */
public final class ProxmoxUsageReader {

  private final ProxmoxApiClient client;

  public ProxmoxUsageReader(ProxmoxApiClient client) {
    this.client = client;
  }

  public static ProxmoxUsageReader connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxUsageReader(new ProxmoxApiClient(endpoint, withRealm(credentials)));
  }

  /**
   * @return usage by Proxmox node name
   */
  public Map<String, NodeUsage> read() {
    JsonNode resources = client.get("/cluster/resources");
    Map<String, List<StorageUsage>> storageByNode = new HashMap<>();
    Map<String, List<String>> storageNames = new HashMap<>();
    Map<String, List<Guest>> guests = new HashMap<>();
    for (JsonNode row : resources) {
      String type = row.path("type").asString("");
      if ("storage".equals(type)) {
        storageNames
            .computeIfAbsent(row.path("node").asString(""), key -> new ArrayList<>())
            .add(row.path("storage").asString(""));
      }
      if (("qemu".equals(type) || "lxc".equals(type)) && row.path("template").asInt(0) != 1) {
        guests
            .computeIfAbsent(row.path("node").asString(""), key -> new ArrayList<>())
            .add(guest(row, type));
      }
      long total = row.path("maxdisk").asLong(0);
      if ("storage".equals(type) && total > 0) {
        String node = row.path("node").asString("");
        String storage = row.path("storage").asString("");
        boolean shared = row.path("shared").asInt(0) == 1;
        storageByNode
            .computeIfAbsent(node, key -> new ArrayList<>())
            .add(
                new StorageUsage(
                    shared ? storage : node + "/" + storage,
                    shared,
                    total,
                    row.path("disk").asLong(0)));
      }
    }

    Map<String, NodeUsage> usage = new LinkedHashMap<>();
    for (JsonNode row : resources) {
      if (!"node".equals(row.path("type").asString(""))) {
        continue;
      }
      String name = row.path("node").asString("");
      if (!"online".equals(row.path("status").asString(""))) {
        usage.put(name, NodeUsage.offline());
        continue;
      }
      int cpus = row.path("maxcpu").asInt(0);
      usage.put(
          name,
          new NodeUsage(
              true,
              cpus,
              // Proxmox reports the load of a node as a fraction of all its CPUs.
              row.path("cpu").asDouble(0) * cpus,
              row.path("maxmem").asLong(0),
              row.path("mem").asLong(0),
              storageByNode.get(name),
              storageNames.get(name),
              guests.getOrDefault(name, List.of()),
              null, // ProxmoxHardwareReader reads the rest.
              null));
    }
    return usage;
  }

  private static Guest guest(JsonNode row, String type) {
    return new Guest(
        row.path("vmid").asString(""),
        row.path("name").asString(""),
        row.path("maxcpu").asInt(0),
        row.path("maxmem").asLong(0) / (1024 * 1024),
        // Containers cannot have any. Those of a VM are in its configuration.
        "lxc".equals(type) ? List.of() : null);
  }

  /** The ticket endpoint needs a realm; inventory sync defaults it to {@code pam} as well. */
  static Map<String, String> withRealm(Map<String, String> credentials) {
    if (credentials == null) {
      return null;
    }
    String username = credentials.get("username");
    if (username == null) {
      return credentials;
    }
    Map<String, String> normalized = new HashMap<>(credentials);
    if (username.contains("@")) {
      normalized.remove("realm");
    } else {
      normalized.putIfAbsent("realm", "pam");
    }
    return normalized;
  }
}
