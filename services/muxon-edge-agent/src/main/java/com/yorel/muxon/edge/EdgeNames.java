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
package com.yorel.muxon.edge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/** Short Linux-safe names derived from Muxon UUIDs. Pure and stable across retries. */
public final class EdgeNames {

  private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

  private EdgeNames() {}

  /** Interface name ({@code mx} + 6 chars). Fits IFNAMSIZ. */
  public static String iface(UUID id) {
    return "mx" + suffix(id);
  }

  /** VRF device name ({@code muxonvrf} + 6 chars). */
  public static String vrf(UUID vpcId) {
    return "muxonvrf" + suffix(vpcId);
  }

  /**
   * Policy-routing table id in {@code 1000..30999}. Different VPC ids map to different tables
   * except for a deliberate hash collision, which the renderer disambiguates.
   */
  public static int tableId(UUID vpcId) {
    byte[] digest = sha256(vpcId);
    int value = ((digest[0] & 0xFF) << 8) | (digest[1] & 0xFF);
    return 1000 + (value % 30000);
  }

  /** Rule preference, distinct from the table id space used by other VPCs. */
  public static int rulePref(UUID subnetId) {
    byte[] digest = sha256(subnetId);
    int value = ((digest[2] & 0xFF) << 8) | (digest[3] & 0xFF);
    return 32000 + (value % 20000);
  }

  static String suffix(UUID id) {
    if (id == null) {
      throw new IllegalArgumentException("id is required");
    }
    byte[] digest = sha256(id);
    int bits =
        ((digest[0] & 0xFF) << 22)
            | ((digest[1] & 0xFF) << 14)
            | ((digest[2] & 0xFF) << 6)
            | ((digest[3] & 0xFF) >>> 2);
    StringBuilder name = new StringBuilder(6);
    for (int shift = 25; shift >= 0; shift -= 5) {
      name.append(BASE32[(bits >>> shift) & 0x1F]);
    }
    return name.toString();
  }

  private static byte[] sha256(UUID id) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(id.toString().getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException("SHA-256 is required for edge naming", e);
    }
  }
}
