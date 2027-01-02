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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * Deterministic Proxmox-safe VNet naming.
 *
 * <p>A VNet id is {@code mx} plus six lowercase base32 characters derived from SHA-256 over the
 * Muxon subnet UUID (30 bits of entropy, always 8 characters). PVE VNet ids are short and
 * cluster-visible, so determinism makes retries converge on the same object instead of leaking one
 * VNet per attempt — but a name alone never proves ownership (see {@link ProxmoxSubnetOwnership}).
 */
public final class ProxmoxVnetNaming {

  private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

  private ProxmoxVnetNaming() {}

  /** Derives the VNet id for a Muxon subnet. Pure function of {@code subnetId}. */
  public static String vnetForSubnet(UUID subnetId) {
    if (subnetId == null) {
      throw new IllegalArgumentException("subnetId is required for VNet naming");
    }
    return nameFor(subnetId);
  }

  /** {@code mx} and six characters that always come out the same for this ID. */
  static String nameFor(UUID id) {
    byte[] digest = sha256(id.toString().getBytes(StandardCharsets.UTF_8));
    StringBuilder name = new StringBuilder("mx");
    int bits =
        ((digest[0] & 0xFF) << 22)
            | ((digest[1] & 0xFF) << 14)
            | ((digest[2] & 0xFF) << 6)
            | ((digest[3] & 0xFF) >>> 2);
    for (int shift = 25; shift >= 0; shift -= 5) {
      name.append(BASE32[(bits >>> shift) & 0x1F]);
    }
    return name.toString();
  }

  private static byte[] sha256(byte[] input) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(input);
    } catch (Exception e) {
      throw new IllegalStateException("SHA-256 is required for VNet naming", e);
    }
  }
}
