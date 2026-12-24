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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class Ipv4Test {

  @Test
  void onlyPlainAddressesPass() {
    assertTrue(Ipv4.isAddress("10.0.0.1"));
    assertFalse(Ipv4.isAddress("10.0.0.256"));
    assertFalse(Ipv4.isAddress("10.0.0.1; flush ruleset"));
    assertFalse(Ipv4.isAddress("fd00::1"));
    assertFalse(Ipv4.isAddress(null));
    assertTrue(Ipv4.isCidr("0.0.0.0/0"));
    assertFalse(Ipv4.isCidr("10.0.0.0/33"));
    assertFalse(Ipv4.isCidr("10.0.0.0"));
  }

  @Test
  void blocksAreComputedFromTheNetworkAddress() {
    assertEquals("203.0.113.8", Ipv4.toText(Ipv4.network("203.0.113.13/29")));
    assertEquals(8, Ipv4.size("203.0.113.8/29"));
    assertTrue(Ipv4.contains("203.0.113.8/29", "203.0.113.15"));
    assertFalse(Ipv4.contains("203.0.113.8/29", "203.0.113.16"));
    assertTrue(Ipv4.contains("0.0.0.0/0", "255.255.255.255"));
    assertFalse(Ipv4.contains("10.0.0.0/24", "fd00::1"));
  }
}
