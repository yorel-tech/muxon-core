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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Grows a disk that was copied from an image. Proxmox gives such a disk the size of the image and
 * ignores any size asked for on create.
 */
final class ProxmoxDiskResizer {

  private static final Logger logger = LoggerFactory.getLogger(ProxmoxDiskResizer.class);

  private static final Duration TASK_TIMEOUT = Duration.ofMinutes(5);
  private static final Pattern SIZE =
      Pattern.compile("(?:^|,)size=(\\d+(?:\\.\\d+)?)([KMGT]?)(?:,|$)");

  private final ProxmoxApiClient client;

  ProxmoxDiskResizer(ProxmoxApiClient client) {
    this.client = client;
  }

  static ProxmoxDiskResizer connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxDiskResizer(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /** Grows the disk to the given size. Proxmox cannot shrink disks, so a larger disk is kept. */
  void growTo(String node, int vmid, String disk, long sizeMb) {
    String vmPath = "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid;
    String config = client.get(vmPath + "/config").path(disk).asString("");
    BigDecimal currentMb = sizeMb(config);
    if (currentMb.compareTo(BigDecimal.valueOf(sizeMb)) >= 0) {
      logger.debug("Disk {} of Proxmox VM {} already has {} MB", disk, vmid, currentMb);
      return;
    }
    String upid =
        client.putForm(vmPath + "/resize", Map.of("disk", disk, "size", sizeMb + "M")).asString("");
    // Older Proxmox versions resize before they answer and return no task.
    if (!upid.isBlank()) {
      new ProxmoxTaskPoller(client).awaitOrThrow(node, upid, TASK_TIMEOUT);
    }
  }

  /**
   * Reads the size from a disk's config value, such as {@code local-lvm:vm-1-disk-0,size=3584M}.
   */
  static BigDecimal sizeMb(String diskConfig) {
    Matcher matcher = SIZE.matcher(diskConfig);
    if (!matcher.find()) {
      throw new IllegalStateException("Proxmox reported no disk size: '" + diskConfig + "'");
    }
    BigDecimal value = new BigDecimal(matcher.group(1));
    BigDecimal kilo = BigDecimal.valueOf(1024);
    return switch (matcher.group(2)) {
      case "K" -> value.divide(kilo);
      case "M" -> value;
      case "G" -> value.multiply(kilo);
      case "T" -> value.multiply(kilo).multiply(kilo);
      default -> value.divide(kilo).divide(kilo);
    };
  }
}
