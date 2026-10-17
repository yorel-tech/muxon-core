/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Pins deterministic, Proxmox-safe VNet naming. */
class ProxmoxVnetNamingTest {

  @Test
  void namingIsDeterministic() {
    UUID subnet = UUID.randomUUID();
    assertEquals(ProxmoxVnetNaming.vnetForSubnet(subnet), ProxmoxVnetNaming.vnetForSubnet(subnet));
  }

  @Test
  void namesAreShortAndProxmoxSafe() {
    for (int i = 0; i < 25; i++) {
      String vnet = ProxmoxVnetNaming.vnetForSubnet(UUID.randomUUID());
      assertEquals(8, vnet.length());
      assertTrue(vnet.startsWith("mx"));
      assertTrue(vnet.matches("mx[a-z2-7]{6}"), vnet);
    }
  }

  @Test
  void distinctSubnetsGetDistinctNames() {
    Set<String> names = new HashSet<>();
    for (int i = 0; i < 100; i++) {
      names.add(ProxmoxVnetNaming.vnetForSubnet(UUID.randomUUID()));
    }
    assertEquals(100, names.size());
  }

  @Test
  void nullSubnetIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVnetNaming.vnetForSubnet(null));
  }
}
