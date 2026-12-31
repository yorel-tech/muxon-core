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

import com.yorel.muxon.providers.VmIsoDetachProviderRequest;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * The CD-ROM drives of a Proxmox VM. {@code ide2} holds the seed or answer disk, {@code ide0} the
 * install ISO, and {@code sata0} to {@code sata5} other ISOs.
 */
final class ProxmoxCdromSlots {

  static final int SATA_SLOTS = 6;

  private static final String ATTACHING = "attachingIso";
  private static final String INSTALL_SLOT = "ide0";
  private static final String EMPTY = "none,media=cdrom";
  private static final Pattern USER_SLOT = Pattern.compile("ide0|sata[0-5]");
  private static final String CONTENT_LIBRARIES = "/content-libraries/";

  private final ProxmoxApiClient client;

  ProxmoxCdromSlots(ProxmoxApiClient client) {
    this.client = client;
  }

  static ProxmoxCdromSlots connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxCdromSlots(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /**
   * The volume a library ISO was replicated to. {@link ProxmoxStorageUploader} puts it in {@code
   * local} storage under a name derived from the library, the item and the file.
   */
  static String isoVolumeId(String providerRelativePath) {
    String path = providerRelativePath == null ? "" : providerRelativePath;
    int start = path.indexOf(CONTENT_LIBRARIES);
    if (start < 0) {
      throw new IllegalArgumentException("Not a content library ISO: " + path);
    }
    String[] parts = path.substring(start + CONTENT_LIBRARIES.length()).split("/", 3);
    if (parts.length < 3 || parts[2].isBlank()) {
      throw new IllegalArgumentException("Not a content library ISO: " + path);
    }
    return "local:iso/"
        + ProxmoxStorageUploader.encodeMuxonUploadFilename(
            UUID.fromString(parts[0]),
            UUID.fromString(parts[1]),
            parts[2].substring(parts[2].lastIndexOf('/') + 1));
  }

  /** Puts the ISO in the first free SATA drive and returns that drive's name. */
  String attach(String node, int vmid, String volumeId) {
    JsonNode config = client.get(configPath(node, vmid));
    CommandCheckpoint checkpoint = CommandCheckpoint.current();
    if (checkpoint.state().get(ATTACHING) instanceof String slot
        && volumeId.equals(config.path(slot).asString("").split(",", 2)[0])) {
      return slot; // An earlier attempt at this command got this far.
    }
    for (int i = 0; i < SATA_SLOTS; i++) {
      String slot = "sata" + i;
      String current = config.path(slot).asString("");
      if (current.isBlank() || current.startsWith("none")) {
        checkpoint.put(Map.of(ATTACHING, slot));
        client.putForm(configPath(node, vmid), Map.of(slot, volumeId + ",media=cdrom"));
        return slot;
      }
    }
    throw new IllegalStateException("No free CD-ROM drive");
  }

  /**
   * Empties a drive. {@link VmIsoDetachProviderRequest#deviceName()} is {@code install} for the
   * install ISO, or a drive name. The seed drive cannot be named.
   */
  void detach(String node, int vmid, String device) {
    String slot = "install".equals(device) ? INSTALL_SLOT : device;
    if (slot == null || !USER_SLOT.matcher(slot).matches()) {
      throw new IllegalArgumentException("Not an ISO drive of this VM: " + device);
    }
    client.putForm(configPath(node, vmid), Map.of(slot, EMPTY));
  }

  private static String configPath(String node, int vmid) {
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid + "/config";
  }
}
