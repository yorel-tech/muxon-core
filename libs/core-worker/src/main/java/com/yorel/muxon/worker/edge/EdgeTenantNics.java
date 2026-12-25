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
package com.yorel.muxon.worker.edge;

import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.providers.network.EdgeNodeCapabilities;
import java.util.UUID;

/** Connects the edge machine to tenant segments. */
public interface EdgeTenantNics {

  /**
   * One NIC, or one VLAN on a trunk NIC, that Muxon added to an edge machine.
   *
   * @param vlan null for an SDN network
   * @param trunk true if the NIC carries several VLANs
   */
  record Nic(
      UUID subnetId,
      UUID providerId,
      String node,
      String vmId,
      String bridge,
      Integer vlan,
      boolean trunk,
      String mac) {

    /** How the edge agent finds the interface. */
    String attachment() {
      return "mac=" + mac + (trunk ? ",vlan=" + vlan : "");
    }
  }

  /**
   * Attaches the segment if it is not attached yet. Returns null when the provider of the subnet
   * cannot attach NICs; the interface must then already exist on the edge machine.
   */
  Nic attach(SubnetEntity subnet, EdgeNodeCapabilities edge);

  /** Removes a NIC that {@link #attach} added. */
  void detach(Nic nic);
}
