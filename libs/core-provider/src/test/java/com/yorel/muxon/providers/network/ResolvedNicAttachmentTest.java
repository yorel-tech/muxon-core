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
package com.yorel.muxon.providers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ResolvedNicAttachmentTest {

  @Test
  void legacyBridgeFactoryKeepsPreviousMeaning() {
    ResolvedNicAttachment attachment = ResolvedNicAttachment.bridge("vmbr0");
    assertEquals(ResolvedNicAttachment.AttachmentType.BRIDGE, attachment.attachmentType());
    assertEquals("vmbr0", attachment.bridgeName());
    assertEquals("vmbr0", attachment.getEffectiveName());
    assertEquals("vmbr0", attachment.attachmentName());
    assertEquals("virtio", attachment.model());
    assertFalse(attachment.firewallEnabled());
    assertNull(attachment.vlanTag());
  }

  @Test
  void legacyNetworkFactoryKeepsPreviousMeaning() {
    ResolvedNicAttachment attachment = ResolvedNicAttachment.network("muxon-subnet-1");
    assertEquals(ResolvedNicAttachment.AttachmentType.NETWORK, attachment.attachmentType());
    assertEquals("muxon-subnet-1", attachment.networkName());
    assertEquals("muxon-subnet-1", attachment.getEffectiveName());
  }

  @Test
  void taggedBridgeCarriesVlanAndFirewall() {
    ResolvedNicAttachment attachment = ResolvedNicAttachment.taggedBridge("vmbr0", 120);
    assertEquals(ResolvedNicAttachment.AttachmentType.BRIDGE, attachment.attachmentType());
    assertEquals(Integer.valueOf(120), attachment.vlanTag());
    assertTrue(attachment.firewallEnabled());
    assertEquals("vmbr0", attachment.getEffectiveName());
  }

  @Test
  void vnetAttachmentReferencesClusterVnet() {
    ResolvedNicAttachment attachment = ResolvedNicAttachment.vnet("mx4f7k2q");
    assertEquals(ResolvedNicAttachment.AttachmentType.VNET, attachment.attachmentType());
    assertEquals("mx4f7k2q", attachment.getEffectiveName());
    assertTrue(attachment.firewallEnabled());
  }

  @Test
  void vlanTagOutsideValidRangeIsRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> ResolvedNicAttachment.taggedBridge("vmbr0", 0));
    assertThrows(
        IllegalArgumentException.class, () -> ResolvedNicAttachment.taggedBridge("vmbr0", 4095));
  }

  @Test
  void mtuOutsideValidRangeIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ResolvedNicAttachment(
                ResolvedNicAttachment.AttachmentType.BRIDGE,
                null,
                "vmbr0",
                null,
                "virtio",
                null,
                false,
                null,
                100,
                Map.of()));
  }

  @Test
  void providerMetadataDefaultsToEmptyAndIsImmutable() {
    ResolvedNicAttachment attachment = ResolvedNicAttachment.bridge("vmbr0");
    assertTrue(attachment.providerMetadata().isEmpty());
    assertThrows(
        UnsupportedOperationException.class, () -> attachment.providerMetadata().put("k", "v"));
  }
}
