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
 * Deterministic Proxmox firewall names and the ownership comment that selects what Muxon may
 * change. A group or rule without this marker is operator-owned and is never updated or deleted.
 */
public final class ProxmoxSecurityGroupNames {

  static final String MARKER = "muxon sg=";

  private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

  private ProxmoxSecurityGroupNames() {}

  /** Cluster firewall group for one Muxon security group. Always 8 characters. */
  public static String groupName(UUID securityGroupId) {
    return "sg" + suffix(securityGroupId);
  }

  /** Cluster IP set holding learned member addresses of one security group. */
  public static String ipSetName(UUID securityGroupId) {
    return "ip" + suffix(securityGroupId);
  }

  /** PVE source/dest reference to {@link #ipSetName}. */
  public static String ipSetRef(UUID securityGroupId) {
    return "+" + ipSetName(securityGroupId);
  }

  /** Ownership comment stamped on the group, its rules, and its IP-set entries. */
  public static String comment(UUID securityGroupId, String revision) {
    requireId(securityGroupId);
    if (revision == null || revision.isBlank()) {
      throw new IllegalArgumentException("firewall revision is required");
    }
    return MARKER + securityGroupId + " rev=" + revision;
  }

  /** True when {@code comment} was written for this security group. */
  public static boolean ownedBy(String comment, UUID securityGroupId) {
    return comment != null && securityGroupId != null && comment.contains(MARKER + securityGroupId);
  }

  /** Eight hex characters over the canonical policy text. */
  public static String revision(String canonical) {
    byte[] digest = sha256((canonical == null ? "" : canonical).getBytes(StandardCharsets.UTF_8));
    StringBuilder hex = new StringBuilder();
    for (int i = 0; i < 4; i++) {
      hex.append(String.format("%02x", digest[i]));
    }
    return hex.toString();
  }

  private static String suffix(UUID securityGroupId) {
    requireId(securityGroupId);
    byte[] digest = sha256(securityGroupId.toString().getBytes(StandardCharsets.UTF_8));
    int bits =
        ((digest[0] & 0xFF) << 22)
            | ((digest[1] & 0xFF) << 14)
            | ((digest[2] & 0xFF) << 6)
            | ((digest[3] & 0xFF) >>> 2);
    StringBuilder name = new StringBuilder();
    for (int shift = 25; shift >= 0; shift -= 5) {
      name.append(BASE32[(bits >>> shift) & 0x1F]);
    }
    return name.toString();
  }

  private static void requireId(UUID securityGroupId) {
    if (securityGroupId == null) {
      throw new IllegalArgumentException("security group id is required");
    }
  }

  private static byte[] sha256(byte[] input) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(input);
    } catch (Exception e) {
      throw new IllegalStateException("SHA-256 is required for firewall naming", e);
    }
  }
}
