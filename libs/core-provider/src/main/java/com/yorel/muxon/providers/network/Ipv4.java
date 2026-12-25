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

import java.util.regex.Pattern;

/** Strict IPv4 parsing. These values end up in firewall rules, so nothing else may get through. */
public final class Ipv4 {

  private static final Pattern ADDRESS = Pattern.compile("(?:\\d{1,3}\\.){3}\\d{1,3}");

  private Ipv4() {}

  public static boolean isAddress(String value) {
    if (value == null || !ADDRESS.matcher(value).matches()) {
      return false;
    }
    for (String octet : value.split("\\.")) {
      if (Integer.parseInt(octet) > 255) {
        return false;
      }
    }
    return true;
  }

  public static boolean isCidr(String value) {
    if (value == null) {
      return false;
    }
    int slash = value.indexOf('/');
    return slash > 0
        && isAddress(value.substring(0, slash))
        && value.substring(slash + 1).matches("[0-9]|[12][0-9]|3[0-2]");
  }

  public static long toLong(String address) {
    if (!isAddress(address)) {
      throw new IllegalArgumentException("not an IPv4 address: " + address);
    }
    long value = 0;
    for (String octet : address.split("\\.")) {
      value = (value << 8) | Integer.parseInt(octet);
    }
    return value;
  }

  public static String toText(long address) {
    return ((address >> 24) & 255)
        + "."
        + ((address >> 16) & 255)
        + "."
        + ((address >> 8) & 255)
        + "."
        + (address & 255);
  }

  /** First address of the block, whatever host bits the CIDR carries. */
  public static long network(String cidr) {
    long size = size(cidr);
    return toLong(cidr.substring(0, cidr.indexOf('/'))) / size * size;
  }

  public static long size(String cidr) {
    if (!isCidr(cidr)) {
      throw new IllegalArgumentException("not an IPv4 CIDR: " + cidr);
    }
    return 1L << (32 - Integer.parseInt(cidr.substring(cidr.indexOf('/') + 1)));
  }

  /** True when the two blocks share at least one address. */
  public static boolean overlaps(String first, String second) {
    return network(first) < network(second) + size(second)
        && network(second) < network(first) + size(first);
  }

  /** False for anything that is not IPv4. */
  public static boolean contains(String cidr, String address) {
    if (!isCidr(cidr) || !isAddress(address)) {
      return false;
    }
    long offset = toLong(address) - network(cidr);
    return offset >= 0 && offset < size(cidr);
  }

  /** False when either value is not an IPv4 CIDR. */
  public static boolean overlaps(String first, String second) {
    if (!isCidr(first) || !isCidr(second)) {
      return false;
    }
    return network(first) < network(second) + size(second)
        && network(second) < network(first) + size(first);
  }
}
