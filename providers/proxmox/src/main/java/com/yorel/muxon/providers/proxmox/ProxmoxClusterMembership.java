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

import com.yorel.muxon.providers.proxmox.ProxmoxAddresses.Address;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/** Checks that all addresses of a provider are nodes of one Proxmox cluster. */
public final class ProxmoxClusterMembership {

  private ProxmoxClusterMembership() {}

  /**
   * Signs in at each address by itself, so that no address stands in for another.
   *
   * @throws IllegalArgumentException if an address does not answer, is not trusted or belongs to
   *     another cluster
   */
  public static void verify(String endpoint, Map<String, String> credentials) {
    List<Address> all = ProxmoxAddresses.of(endpoint, credentials).inConfiguredOrder();
    if (all.stream().map(Address::endpoint).distinct().count() < all.size()) {
      throw new IllegalArgumentException("Each address of a provider can be listed only once");
    }
    String expected = members(all.getFirst());
    for (Address address : all.subList(1, all.size())) {
      if (!members(address).equals(expected)) {
        throw new IllegalArgumentException(
            address.endpoint() + " does not belong to the Proxmox cluster of " + endpoint);
      }
    }
  }

  /** The cluster name with the name and address of each node. */
  private static String members(Address address) {
    JsonNode status;
    try {
      status =
          new ProxmoxApiClient(
                  address.endpoint(), ProxmoxVmPowerControl.withRealm(address.credentials()))
              .get("/cluster/status");
    } catch (ProxmoxApiException e) {
      throw new IllegalArgumentException(
          "Could not check " + address.endpoint() + ": " + e.getMessage(), e);
    }
    TreeSet<String> members = new TreeSet<>();
    for (JsonNode row : status) {
      members.add(
          row.path("type").asString("")
              + " "
              + row.path("name").asString("")
              + " "
              + row.path("ip").asString(""));
    }
    return members.toString();
  }
}
