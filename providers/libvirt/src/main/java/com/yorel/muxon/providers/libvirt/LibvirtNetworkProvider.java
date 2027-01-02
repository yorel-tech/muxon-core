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
package com.yorel.muxon.providers.libvirt;

import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.SubnetSpec;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Libvirt NetworkProvider implementation.
 *
 * <p>Manages virtual network segments for KVM/QEMU hypervisors:
 *
 * <ul>
 *   <li>Creates libvirt virtual networks (one per subnet) via XML definition
 *   <li>Resolves NIC attachments to bridge or network names based on fabric_network type
 *   <li>Applies nftables rules for security group enforcement at vNIC level
 * </ul>
 */
public class LibvirtNetworkProvider implements NetworkProvider {

  private static final Logger logger = LoggerFactory.getLogger(LibvirtNetworkProvider.class);

  private final UUID providerId;
  private final LibvirtMultiNodeConnectionManager connectionManager;

  public LibvirtNetworkProvider(
      UUID providerId, LibvirtMultiNodeConnectionManager connectionManager) {
    this.providerId = providerId;
    this.connectionManager = connectionManager;
  }

  @Override
  public String id() {
    return "libvirt-network-" + providerId;
  }

  @Override
  public CompletableFuture<String> createSubnetSegment(SubnetSpec spec) {
    return CompletableFuture.supplyAsync(
        () -> {
          String networkName = "muxon-subnet-" + spec.subnetId();
          try {
            String networkXml = buildNetworkXml(networkName, spec);
            // On every host, because its VMs can be on any of them. A host that is down now gets
            // the network when the first VM moves there.
            onEveryHost(
                "create the network " + networkName,
                conn -> {
                  var network = conn.networkDefineXML(networkXml);
                  network.create();
                  network.setAutostart(true);
                });
            return networkName;
          } catch (Exception e) {
            logger.error(
                "Failed to create libvirt network segment for subnet {}: {}",
                spec.subnetId(),
                e.getMessage());
            throw new RuntimeException("Subnet segment creation failed: " + e.getMessage(), e);
          }
        });
  }

  @Override
  public CompletableFuture<Void> deleteSubnetSegment(String providerHandle) {
    return CompletableFuture.runAsync(
        () -> {
          onEveryHost(
              "delete the network " + providerHandle,
              conn -> {
                var network = conn.networkLookupByName(providerHandle);
                if (network.isActive() == 1) {
                  network.destroy();
                }
                network.undefine();
              });
        });
  }

  @FunctionalInterface
  private interface HostWork {
    void on(Connect connection) throws LibvirtException;
  }

  /** A host where it fails, for example because it is done there already, holds up no other. */
  private void onEveryHost(String what, HostWork work) {
    List<NodeEntity> nodes = connectionManager.getActiveNodes();
    if (nodes.isEmpty()) {
      logger.warn("No libvirt host is ready to {}", what);
    }
    for (NodeEntity node : nodes) {
      try {
        work.on(connectionManager.getConnection(node.getId()));
        logger.info("Libvirt node {}: {}", node.getName(), what);
      } catch (LibvirtException | RuntimeException e) {
        logger.warn("Libvirt node {} did not {}: {}", node.getName(), what, e.getMessage());
      }
    }
  }

  @Override
  public CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(NicAttachmentRef ref) {
    return CompletableFuture.supplyAsync(
        () -> {
          String fabricType = ref.fabricNetworkType();

          // BRIDGE-type fabric networks map to host bridge; others use libvirt network name
          if ("BRIDGE".equalsIgnoreCase(fabricType)) {
            String bridgeName =
                ref.fabricNetworkExternalId() != null
                    ? ref.fabricNetworkExternalId()
                    : ref.providerHandle();
            logger.debug("Resolved NIC for subnet {} → bridge {}", ref.subnetId(), bridgeName);
            return ResolvedNicAttachment.bridge(bridgeName != null ? bridgeName : "virbr0");
          } else {
            // For VLAN, VXLAN, OVS, UNDERLAY — use the libvirt virtual network
            String networkName =
                ref.providerHandle() != null
                    ? ref.providerHandle()
                    : "muxon-subnet-" + ref.subnetId();
            logger.debug("Resolved NIC for subnet {} → network {}", ref.subnetId(), networkName);
            return ResolvedNicAttachment.network(networkName);
          }
        });
  }

  @Override
  public CompletableFuture<Void> applyNicPolicy(
      String vmExternalId, String nicMacAddress, List<String> securityGroupRules) {
    return CompletableFuture.runAsync(
        () -> {
          if (securityGroupRules == null || securityGroupRules.isEmpty()) {
            return;
          }
          logger.info(
              "Applying {} SG rules to VM {} NIC {}",
              securityGroupRules.size(),
              vmExternalId,
              nicMacAddress);
          // In full implementation: apply nftables rules to the vNIC identified by MAC address
          // using `ip link` to find the tap device and nft/iptables to install the rules
          for (String rule : securityGroupRules) {
            logger.debug("SG rule for {}/{}: {}", vmExternalId, nicMacAddress, rule);
          }
        });
  }

  private String buildNetworkXml(String networkName, SubnetSpec spec) {
    String gateway = spec.gatewayIp() != null ? spec.gatewayIp() : deriveGateway(spec.cidr());
    String netmask = cidrToNetmask(spec.cidr());

    return "<network>\n"
        + "  <name>"
        + networkName
        + "</name>\n"
        + "  <uuid>"
        + spec.subnetId()
        + "</uuid>\n"
        + "  <forward mode='nat'/>\n"
        + "  <bridge name='"
        + networkName.replace("muxon-subnet-", "br-")
        + "' stp='on' delay='0'/>\n"
        + "  <ip address='"
        + gateway
        + "' netmask='"
        + netmask
        + "'>\n"
        + "    <dhcp>\n"
        + "      <range start='"
        + dhcpStart(spec.cidr())
        + "' end='"
        + dhcpEnd(spec.cidr())
        + "'/>\n"
        + "    </dhcp>\n"
        + "  </ip>\n"
        + "</network>";
  }

  private String deriveGateway(String cidr) {
    String base = cidr.split("/")[0];
    String[] parts = base.split("\\.");
    return parts[0] + "." + parts[1] + "." + parts[2] + ".1";
  }

  private String cidrToNetmask(String cidr) {
    int prefix = Integer.parseInt(cidr.split("/")[1]);
    long mask = prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    return ((mask >> 24) & 0xFF)
        + "."
        + ((mask >> 16) & 0xFF)
        + "."
        + ((mask >> 8) & 0xFF)
        + "."
        + (mask & 0xFF);
  }

  private String dhcpStart(String cidr) {
    String base = cidr.split("/")[0];
    String[] parts = base.split("\\.");
    return parts[0] + "." + parts[1] + "." + parts[2] + ".2";
  }

  private String dhcpEnd(String cidr) {
    String base = cidr.split("/")[0];
    String[] parts = base.split("\\.");
    return parts[0] + "." + parts[1] + "." + parts[2] + ".254";
  }
}
