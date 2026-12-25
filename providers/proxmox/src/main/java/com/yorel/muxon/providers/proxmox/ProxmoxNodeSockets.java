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

import java.util.Map;
import java.util.OptionalInt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads the physical CPU sockets of a Proxmox node, which the cluster-wide lists leave out. */
public final class ProxmoxNodeSockets {

  private static final Logger log = LoggerFactory.getLogger(ProxmoxNodeSockets.class);

  private final ProxmoxApiClient client;

  ProxmoxNodeSockets(ProxmoxApiClient client) {
    this.client = client;
  }

  public static ProxmoxNodeSockets connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxNodeSockets(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /**
   * @return empty when the node does not answer or does not say
   */
  public OptionalInt read(String node) {
    try {
      int sockets =
          client
              .get("/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/status")
              .path("cpuinfo")
              .path("sockets")
              .asInt(0);
      return sockets > 0 ? OptionalInt.of(sockets) : OptionalInt.empty();
    } catch (RuntimeException e) {
      log.warn("CPU sockets of Proxmox node {} could not be read: {}", node, e.getMessage());
      return OptionalInt.empty();
    }
  }
}
