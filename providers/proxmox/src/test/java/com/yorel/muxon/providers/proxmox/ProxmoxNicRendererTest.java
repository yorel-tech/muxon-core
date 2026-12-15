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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Exact QEMU net strings for VNet, tagged bridge, and the legacy no-subnet device. */
class ProxmoxNicRendererTest {

  @Test
  void rendersVnetThenTaggedBridgeInOrder() {
    ResolvedNicAttachment vnet = ResolvedNicAttachment.vnet("mx4f7k2q");
    ResolvedNicAttachment vlan =
        new ResolvedNicAttachment(
            ResolvedNicAttachment.AttachmentType.BRIDGE,
            null,
            "vmbr0",
            120,
            "virtio",
            "AA:BB:CC:DD:EE:FF",
            true,
            50,
            1500,
            Map.of());

    List<String> devices = ProxmoxNicRenderer.renderAll(List.of(vnet, vlan));

    assertEquals(
        List.of(
            "virtio,bridge=mx4f7k2q,firewall=1",
            "virtio=AA:BB:CC:DD:EE:FF,bridge=vmbr0,tag=120,firewall=1,rate=50,mtu=1500"),
        devices);
  }

  @Test
  void legacyDeviceIsVmbr0AndCanBeDisabled() {
    assertEquals("virtio,bridge=vmbr0", ProxmoxNicRenderer.LEGACY_DEVICE);
    assertTrue(ProxmoxNicRenderer.legacyEnabled(Map.of()));
    assertFalse(ProxmoxNicRenderer.legacyEnabled(Map.of("legacyVmbr0Nic", "false")));
  }

  @Test
  void subnetAttachmentWithoutANameFails() {
    ResolvedNicAttachment blank =
        new ResolvedNicAttachment(
            ResolvedNicAttachment.AttachmentType.VNET,
            " ",
            null,
            null,
            "virtio",
            null,
            true,
            null,
            null,
            Map.of());
    assertThrows(IllegalArgumentException.class, () -> ProxmoxNicRenderer.render(blank));
  }
}
