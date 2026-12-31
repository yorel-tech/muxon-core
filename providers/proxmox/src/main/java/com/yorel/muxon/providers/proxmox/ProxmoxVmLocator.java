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

import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** Finds the node of a VM. VMs move between nodes, so it is looked up for every operation. */
final class ProxmoxVmLocator {

  private ProxmoxVmLocator() {}

  /** The VM's node, or nothing when the cluster has no VM with this number. */
  static Optional<String> find(ProxmoxApiClient client, int vmid) {
    for (JsonNode row : client.get("/cluster/resources?type=vm")) {
      if ("qemu".equals(row.path("type").asString("")) && row.path("vmid").asInt(-1) == vmid) {
        return Optional.of(row.path("node").asString(""));
      }
    }
    return Optional.empty();
  }

  static String require(ProxmoxApiClient client, int vmid) {
    return find(client, vmid)
        .orElseThrow(
            () ->
                new ProxmoxApiException(
                    ProxmoxApiException.Kind.NOT_FOUND,
                    -1,
                    "VM " + vmid + " not found on the Proxmox cluster"));
  }
}
