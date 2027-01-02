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

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Request;
import com.yorel.muxon.providers.network.EdgeNodeCapabilities;
import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec.SubnetProviderHandle;
import com.yorel.muxon.providers.proxmox.ProxmoxApiClient;
import com.yorel.muxon.providers.proxmox.ProxmoxEdgeNicAttacher;
import org.springframework.stereotype.Component;

/** Hot-plugs tenant NICs into an edge machine that runs on Proxmox. */
@Component
public class ProxmoxEdgeTenantNics implements EdgeTenantNics {

  private final ProviderRepository providers;
  private final ProxmoxEdgeNicAttacher attacher = new ProxmoxEdgeNicAttacher();

  public ProxmoxEdgeTenantNics(ProviderRepository providers) {
    this.providers = providers;
  }

  @Override
  public Nic attach(SubnetEntity subnet, EdgeNodeCapabilities edge) {
    FabricNetworkEntity fabric = subnet.getFabricNetwork();
    ProviderEntity provider =
        fabric == null || fabric.getNodeCluster() == null
            ? null
            : fabric.getNodeCluster().getProvider();
    if (provider == null || provider.getType() != ProviderType.PROXMOX) {
      return null;
    }
    rejectSimpleZone(subnet, fabric);
    SubnetProviderHandle handle =
        SubnetProviderHandleCodec.decode(subnet.getProviderHandle(), provider.getId());
    boolean sdn = handle.vnet() != null;
    boolean trunk = !sdn && "VLAN_TRUNK".equals(edge.attachmentMode());
    String bridge = sdn ? handle.vnet() : handle.bridge();
    Integer vlan = sdn ? null : handle.vlan();
    String mode = sdn ? "SDN_VNET" : trunk ? "VLAN_TRUNK" : "TAGGED_NIC";
    String mac =
        attacher.attachAndReadMac(
            client(provider),
            edge.providerNode(),
            edge.providerVmId(),
            new Request(
                mode,
                edge.publicBridge(),
                handle.bridge(),
                handle.vnet(),
                vlan,
                edge.maxNics(),
                edge.maxSubnets(),
                fabric.getZoneMtu()));
    return new Nic(
        subnet.getId(),
        provider.getId(),
        edge.providerNode(),
        edge.providerVmId(),
        bridge,
        vlan,
        trunk,
        mac);
  }

  @Override
  public void detach(Nic nic) {
    ProviderEntity provider = providers.findById(nic.providerId()).orElse(null);
    if (provider != null) {
      attacher.detach(client(provider), nic.node(), nic.vmId(), nic.bridge(), nic.vlan());
    }
  }

  /**
   * In a simple zone every Proxmox host answers for the subnet gateway itself, so traffic never
   * reaches the edge node.
   */
  private static void rejectSimpleZone(SubnetEntity subnet, FabricNetworkEntity fabric) {
    if (fabric.getConfig() == null || fabric.getConfig().isBlank()) {
      return;
    }
    if (FabricNetworkConfigCodec.parse(fabric.getConfig()) instanceof FabricNetworkConfig.Sdn sdn
        && "simple".equalsIgnoreCase(sdn.zoneType())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "subnet "
              + subnet.getId()
              + " is in an SDN simple zone, where the Proxmox hosts own the gateway address; "
              + "gateways, floating IPs, and load balancers need a vlan or vxlan zone");
    }
  }

  private static ProxmoxApiClient client(ProviderEntity provider) {
    return new ProxmoxApiClient(provider.getEndpoint(), provider.getConnectionCredentials());
  }
}
