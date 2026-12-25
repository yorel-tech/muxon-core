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

import java.util.ArrayList;
import java.util.List;

/**
 * Derives Proxmox {@code dhcp-range} ({@code start-address=A,end-address=B}) entries from a subnet
 * CIDR.
 *
 * <p>The ranges cover every usable host address except the gateway: the network and broadcast
 * addresses are never handed out, and a mid-range gateway splits the pool into two ranges. IPv6 and
 * subnets with no usable hosts yield no ranges (IPv6 is out of scope for this change).
 */
public final class ProxmoxDhcpRanges {

  private ProxmoxDhcpRanges() {}

  /** Usable-host ranges for {@code cidr}, excluding {@code gatewayIp}. */
  public static List<String> forSubnet(String cidr, String gatewayIp) {
    long[] bounds = parseCidr(cidr);
    if (bounds == null) {
      return List.of();
    }
    long network = bounds[0];
    long broadcast = bounds[1];
    if (broadcast - network < 2) {
      return List.of();
    }
    long first = network + 1;
    long last = broadcast - 1;
    Long gateway = gatewayIp == null ? null : parseIpv4(gatewayIp.trim());
    List<String> ranges = new ArrayList<>();
    if (gateway != null && gateway >= first && gateway <= last) {
      addRange(ranges, first, gateway - 1);
      addRange(ranges, gateway + 1, last);
    } else {
      addRange(ranges, first, last);
    }
    return List.copyOf(ranges);
  }

  private static void addRange(List<String> ranges, long start, long end) {
    if (start <= end) {
      ranges.add(entry(format(start), format(end)));
    }
  }

  /** One {@code dhcp-range} value as Proxmox expects it. */
  static String entry(String start, String end) {
    return "start-address=" + start + ",end-address=" + end;
  }

  /** Returns {@code [network, broadcast]} for an IPv4 CIDR, or null when unusable. */
  private static long[] parseCidr(String cidr) {
    if (cidr == null) {
      return null;
    }
    String[] parts = cidr.trim().split("/", -1);
    if (parts.length != 2) {
      return null;
    }
    Long base = parseIpv4(parts[0]);
    int prefix;
    try {
      prefix = Integer.parseInt(parts[1].trim());
    } catch (NumberFormatException e) {
      return null;
    }
    if (base == null || prefix < 0 || prefix > 32) {
      return null;
    }
    long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    long network = base & mask;
    return new long[] {network, network | (~mask & 0xFFFFFFFFL)};
  }

  private static Long parseIpv4(String ip) {
    String[] parts = ip.split("\\.", -1);
    if (parts.length != 4) {
      return null;
    }
    long value = 0;
    for (String part : parts) {
      int octet;
      try {
        octet = Integer.parseInt(part);
      } catch (NumberFormatException e) {
        return null;
      }
      if (octet < 0 || octet > 255) {
        return null;
      }
      value = (value << 8) | octet;
    }
    return value;
  }

  private static String format(long ip) {
    return ((ip >>> 24) & 0xFF)
        + "."
        + ((ip >>> 16) & 0xFF)
        + "."
        + ((ip >>> 8) & 0xFF)
        + "."
        + (ip & 0xFF);
  }
}
