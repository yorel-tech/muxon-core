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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** DHCP range derivation from CIDR minus gateway. */
class ProxmoxDhcpRangesTest {

  @Test
  void leadingGatewayYieldsSingleRange() {
    assertEquals(
        List.of(ProxmoxDhcpRanges.entry("10.20.0.2", "10.20.0.254")),
        ProxmoxDhcpRanges.forSubnet("10.20.0.0/24", "10.20.0.1"));
  }

  @Test
  void midRangeGatewaySplitsThePool() {
    assertEquals(
        List.of(
            ProxmoxDhcpRanges.entry("10.20.0.1", "10.20.0.99"),
            ProxmoxDhcpRanges.entry("10.20.0.101", "10.20.0.254")),
        ProxmoxDhcpRanges.forSubnet("10.20.0.0/24", "10.20.0.100"));
  }

  @Test
  void trailingGatewayYieldsSingleRange() {
    assertEquals(
        List.of(ProxmoxDhcpRanges.entry("192.168.5.1", "192.168.5.253")),
        ProxmoxDhcpRanges.forSubnet("192.168.5.0/24", "192.168.5.254"));
  }

  @Test
  void outsideGatewayLeavesFullRange() {
    assertEquals(
        List.of(ProxmoxDhcpRanges.entry("10.20.0.1", "10.20.0.254")),
        ProxmoxDhcpRanges.forSubnet("10.20.0.0/24", "10.99.0.1"));
    assertEquals(
        List.of(ProxmoxDhcpRanges.entry("10.20.0.1", "10.20.0.254")),
        ProxmoxDhcpRanges.forSubnet("10.20.0.0/24", null));
  }

  @Test
  void tinySubnetsYieldNoRanges() {
    assertTrue(ProxmoxDhcpRanges.forSubnet("10.20.0.0/31", "10.20.0.0").isEmpty());
    assertTrue(ProxmoxDhcpRanges.forSubnet("10.20.0.1/32", "10.20.0.1").isEmpty());
  }

  @Test
  void unusableInputYieldsNoRanges() {
    assertTrue(ProxmoxDhcpRanges.forSubnet(null, "10.20.0.1").isEmpty());
    assertTrue(ProxmoxDhcpRanges.forSubnet("not-a-cidr", "10.20.0.1").isEmpty());
    assertTrue(ProxmoxDhcpRanges.forSubnet("10.20.0.0/33", "10.20.0.1").isEmpty());
    assertTrue(ProxmoxDhcpRanges.forSubnet("2001:db8::/64", "2001:db8::1").isEmpty());
  }

  @Test
  void entriesHaveTheFormatOfProxmox() {
    assertEquals(
        "start-address=10.20.0.2,end-address=10.20.0.9",
        ProxmoxDhcpRanges.entry("10.20.0.2", "10.20.0.9"));
  }
}
