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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class SubnetProviderHandleCodecTest {

  private static final UUID PROVIDER = UUID.fromString("11111111-1111-1111-1111-111111111111");

  @Test
  void sdnHandleRoundTrip() {
    String encoded =
        SubnetProviderHandleCodec.encode(
            PROVIDER, "SDN", "mxzone1", "mx4f7k2q", null, "mx4f7k2q", null);
    SubnetProviderHandleCodec.SubnetProviderHandle decoded =
        SubnetProviderHandleCodec.decode(encoded, PROVIDER);
    assertEquals(1, decoded.v());
    assertEquals(PROVIDER, decoded.providerId());
    assertEquals("SDN", decoded.mode());
    assertEquals("mx4f7k2q", decoded.vnet());
    assertTrue(decoded.digest() != null && !decoded.digest().isBlank());
  }

  @Test
  void bridgeVlanHandleRoundTrip() {
    String encoded =
        SubnetProviderHandleCodec.encode(PROVIDER, "BRIDGE_VLAN", null, null, null, "vmbr0", 120);
    SubnetProviderHandleCodec.SubnetProviderHandle decoded =
        SubnetProviderHandleCodec.decode(encoded, PROVIDER);
    assertEquals("vmbr0", decoded.bridge());
    assertEquals(Integer.valueOf(120), decoded.vlan());
  }

  @Test
  void tamperedFieldFailsIntegrityCheck() {
    String encoded =
        SubnetProviderHandleCodec.encode(
            PROVIDER, "SDN", "mxzone1", "mx4f7k2q", null, "mx4f7k2q", null);
    String tampered = encoded.replace("mx4f7k2q", "mx9x9x9x");
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () -> SubnetProviderHandleCodec.decode(tampered, PROVIDER));
    assertEquals("digest", failure.getField());
  }

  @Test
  void wrongProviderIsRejected() {
    String encoded =
        SubnetProviderHandleCodec.encode(
            PROVIDER, "SDN", "mxzone1", "mx4f7k2q", null, "mx4f7k2q", null);
    UUID other = UUID.fromString("22222222-2222-2222-2222-222222222222");
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class, () -> SubnetProviderHandleCodec.decode(encoded, other));
    assertEquals("providerId", failure.getField());
  }

  @Test
  void malformedJsonIsRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () -> SubnetProviderHandleCodec.decode("not-json", PROVIDER));
    assertEquals("providerHandle", failure.getField());
  }

  @Test
  void unknownVersionIsRejected() {
    String encoded =
        SubnetProviderHandleCodec.encode(
            PROVIDER, "SDN", "mxzone1", "mx4f7k2q", null, "mx4f7k2q", null);
    String future = encoded.replace("\"v\":1", "\"v\":2");
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class, () -> SubnetProviderHandleCodec.decode(future, PROVIDER));
    assertEquals("v", failure.getField());
  }
}
