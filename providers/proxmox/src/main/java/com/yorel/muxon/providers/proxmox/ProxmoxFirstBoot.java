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

import com.yorel.muxon.providers.GuestAgentInfo;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * The first-boot side of a Proxmox VM. Proxmox cannot read files on the Muxon host, so the
 * cloud-init seed ISO is uploaded to the VM's node and attached from there. Progress and addresses
 * are then read through the QEMU guest agent.
 */
final class ProxmoxFirstBoot {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxFirstBoot.class);

  /** Storage that takes ISO uploads on a default Proxmox install. */
  private static final String SEED_STORAGE = "local";

  private static final int UPLOAD_TASK_SECONDS = 120;

  /** Written by cloud-init only once it has finished. */
  private static final String CLOUD_INIT_RESULT = "/run/cloud-init/result.json";

  private final ProxmoxApiClient client;

  ProxmoxFirstBoot(ProxmoxApiClient client) {
    this.client = client;
  }

  static ProxmoxFirstBoot connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxFirstBoot(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  static final String SEED_PREFIX = "muxon-seed-";

  static String seedFileName(UUID vmId) {
    return SEED_PREFIX + vmId + ".iso";
  }

  static String seedVolumeId(String fileName) {
    return SEED_STORAGE + ":iso/" + fileName;
  }

  static void uploadSeed(
      String endpoint, Map<String, String> credentials, String node, Path seed, String fileName)
      throws IOException {
    ProxmoxStorageUploader uploader = new ProxmoxStorageUploader();
    ProxmoxStorageUploader.PveAuthSession session = uploader.authenticate(endpoint, credentials);
    String upid =
        uploader.upload(
            endpoint, session, node, SEED_STORAGE, "iso", fileName, seed, null, sent -> {});
    uploader.waitForTask(endpoint, session, node, upid, UPLOAD_TASK_SECONDS);
  }

  /** Removes an uploaded seed, which can hold a password. A missing file is not an error. */
  void deleteSeed(String node, String fileName) {
    try {
      client.delete(
          "/nodes/"
              + ProxmoxApiClient.encodeSegment(node)
              + "/storage/"
              + SEED_STORAGE
              + "/content/"
              + ProxmoxApiClient.encodeSegment(seedVolumeId(fileName)));
    } catch (RuntimeException e) {
      logger.debug("Could not delete seed {} on node {}: {}", fileName, node, e.getMessage());
    }
  }

  GuestAgentInfo query(String node, int vmid) {
    String agent = "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid + "/agent/";
    JsonNode interfaces;
    try {
      interfaces = client.get(agent + "network-get-interfaces");
    } catch (RuntimeException e) {
      logger.debug("Guest agent of VM {} not reachable yet: {}", vmid, e.getMessage());
      return GuestAgentInfo.unreachable();
    }
    return new GuestAgentInfo(addresses(interfaces), hostname(agent), cloudInitResult(agent), true);
  }

  private static List<String> addresses(JsonNode interfaces) {
    List<String> addresses = new ArrayList<>();
    for (JsonNode nic : interfaces.path("result")) {
      for (JsonNode address : nic.path("ip-addresses")) {
        String ip = address.path("ip-address").asString("");
        // Loopback and link-local addresses cannot be used to reach the VM.
        if (!ip.isBlank()
            && !ip.startsWith("127.")
            && !ip.equals("::1")
            && !ip.startsWith("169.254.")
            && !ip.toLowerCase().startsWith("fe80:")) {
          addresses.add(ip);
        }
      }
    }
    return addresses;
  }

  private String hostname(String agent) {
    try {
      String name =
          client.get(agent + "get-host-name").path("result").path("host-name").asString("");
      return name.isBlank() ? null : name;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private String cloudInitResult(String agent) {
    try {
      String content =
          client
              .get(agent + "file-read?file=" + ProxmoxApiClient.encodeSegment(CLOUD_INIT_RESULT))
              .path("content")
              .asString("");
      return content.isBlank() ? null : content;
    } catch (RuntimeException e) {
      return null;
    }
  }
}
