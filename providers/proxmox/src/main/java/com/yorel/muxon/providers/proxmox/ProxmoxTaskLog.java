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

import static com.yorel.muxon.providers.proxmox.ProxmoxVmPowerControl.withRealm;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** What Proxmox remembers about what people did with its VMs. */
public final class ProxmoxTaskLog {

  private final ProxmoxApiClient client;

  ProxmoxTaskLog(ProxmoxApiClient client) {
    this.client = client;
  }

  public static ProxmoxTaskLog connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxTaskLog(new ProxmoxApiClient(endpoint, withRealm(credentials)));
  }

  /**
   * Who moved a VM last. Needs the right to see the tasks of others, and the log of a node is not
   * kept for long.
   *
   * @param node the one that the VM was on before
   * @param since a move that ended earlier is another one
   */
  public Optional<String> userOfLastMove(String node, String vmid, Instant since) {
    if (node == null) {
      return Optional.empty();
    }
    JsonNode tasks =
        client.get(
            "/nodes/"
                + ProxmoxApiClient.encodeSegment(node)
                + "/tasks?typefilter=qmigrate&source=archive&limit=10&vmid="
                + ProxmoxApiClient.encodeSegment(vmid));
    for (JsonNode task : tasks) {
      if (task.path("status").asString("").equals("OK")
          && task.path("endtime").asLong(0) >= since.getEpochSecond()
          && task.hasNonNull("user")) {
        return Optional.of(task.path("user").asString());
      }
    }
    return Optional.empty();
  }
}
