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
package com.yorel.muxon.proxmox;

import com.yorel.muxon.providers.proxmox.ProxmoxApiClient;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

/**
 * The Proxmox server the tests create VMs on, read directly so that the tests see what is really
 * there and not what Muxon recorded.
 */
final class ProxmoxServer {

  /** The pool Muxon puts VM disks in. */
  static final String DISK_POOL = "local-lvm";

  private final String endpoint;
  private final Map<String, String> credentials = new HashMap<>();
  private final ProxmoxApiClient client;

  private ProxmoxServer() {
    endpoint = required("MUXON_ITS_PROXMOX_ENDPOINT");
    // Muxon needs a user and password: Proxmox accepts no API token for image uploads.
    credentials.put("username", required("MUXON_ITS_PROXMOX_USERNAME"));
    credentials.put("password", required("MUXON_ITS_PROXMOX_PASSWORD"));
    credentials.put("tlsFingerprint", required("MUXON_ITS_PROXMOX_TLS_FINGERPRINT"));
    client = new ProxmoxApiClient(endpoint, credentials);
  }

  /**
   * @throws IllegalStateException if a setting is missing, so that the tests fail and are not
   *     skipped
   */
  static ProxmoxServer fromEnvironment() {
    return new ProxmoxServer();
  }

  private static String required(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          name + " is not set. See dev-docs/integration-tests.md for the Proxmox tests.");
    }
    return value.trim();
  }

  String endpoint() {
    return endpoint;
  }

  Map<String, String> credentials() {
    return Map.copyOf(credentials);
  }

  /** The node a VM is on, or null when Proxmox has no such VM. */
  String nodeOf(String vmid) {
    for (JsonNode vm : client.get("/cluster/resources?type=vm")) {
      if (vmid.equals(vm.path("vmid").asString(""))) {
        return vm.path("node").asString("");
      }
    }
    return null;
  }

  JsonNode config(String node, String vmid) {
    return client.get("/nodes/" + node + "/qemu/" + vmid + "/config");
  }

  /** {@code running} or {@code stopped}. */
  String power(String node, String vmid) {
    return client
        .get("/nodes/" + node + "/qemu/" + vmid + "/status/current")
        .path("status")
        .asString("");
  }

  /** Size in bytes of every volume the VM has in the disk pool, by volume ID. */
  Map<String, Long> volumes(String node, String vmid) {
    return volumes(node, vmid, DISK_POOL);
  }

  /** Size in bytes of every volume the VM has in one storage, by volume ID. */
  Map<String, Long> volumes(String node, String vmid, String storage) {
    Map<String, Long> sizes = new TreeMap<>();
    String path = "/nodes/" + node + "/storage/" + storage + "/content?vmid=" + vmid;
    for (JsonNode volume : client.get(path)) {
      sizes.put(volume.path("volid").asString(""), volume.path("size").asLong(0));
    }
    return sizes;
  }

  /** Creates a stopped VM with one 1 GiB disk, without Muxon, and returns its VMID. */
  String createVm(String name) {
    String vmid = client.get("/cluster/nextid").asString("");
    String node = client.get("/nodes").path(0).path("node").asString("");
    String task =
        client
            .postForm(
                "/nodes/" + node + "/qemu",
                Map.of(
                    "vmid", vmid,
                    "name", name,
                    "cores", "1",
                    "memory", "512",
                    "ostype", "l26",
                    "scsihw", "virtio-scsi-pci",
                    "scsi0", DISK_POOL + ":1",
                    "net0", "virtio,bridge=vmbr0"))
            .asString("");
    new ProxmoxTaskPoller(client).awaitOrThrow(node, task, Duration.ofMinutes(2));
    return vmid;
  }

  /** Adds a directory storage for VM disks, so that there is a second place to put them. */
  void addDiskStorage(String storage) {
    client.postForm(
        "/storage",
        Map.of(
            "storage", storage, "type", "dir", "path", "/var/lib/" + storage, "content", "images"));
  }

  /** Removes the storage from the configuration. Its directory stays on the server. */
  void removeStorage(String storage) {
    client.delete("/storage/" + storage);
  }
}
