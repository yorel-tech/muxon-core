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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Ownership comments: match only on proof, never on name alone. */
class ProxmoxSubnetOwnershipTest {

  private final UUID provider = UUID.randomUUID();
  private final UUID vpc = UUID.randomUUID();
  private final UUID subnet = UUID.randomUUID();

  @Test
  void aliasCarriesFullIdentity() {
    String alias = ProxmoxSubnetOwnership.aliasFor(provider, vpc, subnet);
    assertEquals("muxon provider=" + provider + " vpc=" + vpc + " subnet=" + subnet, alias);
  }

  @Test
  void matchingAliasIsOwned() {
    assertTrue(
        ProxmoxSubnetOwnership.ownedBy(
            ProxmoxSubnetOwnership.aliasFor(provider, vpc, subnet), provider, subnet));
  }

  @Test
  void foreignProviderOrSubnetIsNotOwned() {
    String alias = ProxmoxSubnetOwnership.aliasFor(provider, vpc, subnet);
    assertFalse(ProxmoxSubnetOwnership.ownedBy(alias, UUID.randomUUID(), subnet));
    assertFalse(ProxmoxSubnetOwnership.ownedBy(alias, provider, UUID.randomUUID()));
  }

  @Test
  void absentOrGarbageAliasIsNotOwned() {
    assertFalse(ProxmoxSubnetOwnership.ownedBy(null, provider, subnet));
    assertFalse(ProxmoxSubnetOwnership.ownedBy("  ", provider, subnet));
    assertFalse(ProxmoxSubnetOwnership.ownedBy("operator vnet", provider, subnet));
    assertFalse(
        ProxmoxSubnetOwnership.ownedBy(
            "muxon provider=" + provider + " subnet=" + subnet, provider, subnet));
  }

  @Test
  void requireOwnedPassesOnMatch() {
    ProxmoxSubnetOwnership.requireOwned(
        "mxabc123", ProxmoxSubnetOwnership.aliasFor(provider, vpc, subnet), provider, subnet);
  }

  @Test
  void requireOwnedRefusesUnmanagedVnet() {
    NetworkProviderException failure =
        assertThrows(
            NetworkProviderException.class,
            () -> ProxmoxSubnetOwnership.requireOwned("mxabc123", null, provider, subnet));
    assertEquals(ProviderErrorCategory.CONFLICT, failure.getCategory());
    assertFalse(failure.isRetryable());
    assertTrue(failure.getMessage().contains("renamed or removed"));
  }

  @Test
  void requireOwnedRefusesForeignVnet() {
    UUID otherSubnet = UUID.randomUUID();
    String foreign =
        ProxmoxSubnetOwnership.aliasFor(UUID.randomUUID(), UUID.randomUUID(), otherSubnet);
    NetworkProviderException failure =
        assertThrows(
            NetworkProviderException.class,
            () -> ProxmoxSubnetOwnership.requireOwned("mxabc123", foreign, provider, subnet));
    assertEquals(ProviderErrorCategory.CONFLICT, failure.getCategory());
    assertFalse(failure.isRetryable());
    assertTrue(failure.getMessage().contains("owned by another workload"));
  }

  @Test
  void aliasRequiresAllIds() {
    assertThrows(
        IllegalArgumentException.class, () -> ProxmoxSubnetOwnership.aliasFor(null, vpc, subnet));
  }
}
