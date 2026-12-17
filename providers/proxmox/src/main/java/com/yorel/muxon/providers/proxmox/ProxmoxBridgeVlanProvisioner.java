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

import com.yorel.muxon.providers.network.FabricConfigException;
import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec.SubnetProviderHandle;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.providers.network.VlanPoolAllocator;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterInspector.InspectionResult;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/**
 * Bridge/VLAN segment lifecycle. Muxon never creates host VLAN interfaces: the operator trunk
 * already carries the pool, and each subnet is a reserved tag rendered later as {@code
 * bridge=<fabric>,tag=<vlan>}.
 */
public final class ProxmoxBridgeVlanProvisioner {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final ProxmoxClusterInspector inspector;
  private final Boolean edgeAvailable;

  public ProxmoxBridgeVlanProvisioner(ProxmoxClusterInspector inspector, Boolean edgeAvailable) {
    if (inspector == null) {
      throw new IllegalArgumentException("cluster inspector is required");
    }
    this.inspector = inspector;
    this.edgeAvailable = edgeAvailable;
  }

  /** Validates the trunk and returns a versioned handle. Does not create interfaces. */
  public String provision(SubnetSpec spec) {
    FabricNetworkConfig.BridgeVlan config = requireBridgeConfig(spec);
    int vlan = requireAllocatedVlan(spec, config);
    InspectionResult inspection =
        inspector.inspect(
            spec.eligibleNodeNames() == null
                ? new HashSet<>()
                : new HashSet<>(spec.eligibleNodeNames()));
    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            config, spec.eligibleNodeNames(), inspection, edgeAvailable);
    List<String> errors = new ArrayList<>(report.errors());
    if ("EDGE_DHCP".equalsIgnoreCase(config.addressService()) && edgeAvailable == null) {
      errors.add(
          "bridge/VLAN subnet with EDGE_DHCP address service cannot activate:"
              + " no edge node was verified, so DHCP would be missing");
    }
    if (!errors.isEmpty()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION, String.join("; ", errors));
    }
    return SubnetProviderHandleCodec.encode(
        spec.providerId(), "BRIDGE_VLAN", null, null, null, config.bridge(), vlan, spec.subnetId());
  }

  /** Nothing to delete on the host; the VLAN reservation is released by the worker. */
  public void delete(String providerHandle, java.util.UUID expectedProviderId) {
    SubnetProviderHandle handle =
        SubnetProviderHandleCodec.decode(providerHandle, expectedProviderId);
    if (!"BRIDGE_VLAN".equalsIgnoreCase(handle.mode())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "bridge/VLAN provisioner cannot delete a '" + handle.mode() + "' segment");
    }
  }

  /** Resolves a stored handle to bridge plus tag. Never invents a host VLAN interface. */
  public ResolvedNicAttachment resolve(NicAttachmentRef ref) {
    if (ref == null || ref.providerHandle() == null || ref.providerHandle().isBlank()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "subnet NIC has no provider handle to resolve");
    }
    SubnetProviderHandle handle = SubnetProviderHandleCodec.decode(ref.providerHandle(), null);
    if (!"BRIDGE_VLAN".equalsIgnoreCase(handle.mode())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "bridge/VLAN resolver does not serve mode '" + handle.mode() + "'");
    }
    if (handle.bridge() == null || handle.vlan() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "bridge/VLAN handle is missing bridge or tag");
    }
    return ResolvedNicAttachment.taggedBridge(handle.bridge(), handle.vlan());
  }

  private FabricNetworkConfig.BridgeVlan requireBridgeConfig(SubnetSpec spec) {
    if (spec == null || spec.subnetId() == null || spec.providerId() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "bridge/VLAN subnet spec is missing subnet or provider identity");
    }
    Map<String, Object> raw = spec.fabricConfig() == null ? Map.of() : spec.fabricConfig();
    try {
      FabricNetworkConfig parsed = FabricNetworkConfigCodec.parse(MAPPER.writeValueAsString(raw));
      if (parsed instanceof FabricNetworkConfig.BridgeVlan vlan) {
        if (spec.fabricNetworkExternalId() != null
            && !spec.fabricNetworkExternalId().isBlank()
            && !spec.fabricNetworkExternalId().equals(vlan.bridge())) {
          throw new NetworkProviderException(
              ProviderErrorCategory.INVALID_CONFIGURATION,
              "fabric external id '"
                  + spec.fabricNetworkExternalId()
                  + "' does not match bridge '"
                  + vlan.bridge()
                  + "'");
        }
        return vlan;
      }
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "bridge/VLAN provisioner does not serve mode '" + parsed.realizationMode() + "'");
    } catch (FabricConfigException e) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION, e.getMessage());
    } catch (NetworkProviderException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "fabric config is not usable: " + e.getMessage());
    }
  }

  private int requireAllocatedVlan(SubnetSpec spec, FabricNetworkConfig.BridgeVlan config) {
    Integer vlan = spec.allocatedVlan();
    if (vlan == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "bridge/VLAN subnet " + spec.subnetId() + " has no reserved VLAN tag");
    }
    if (vlan < VlanPoolAllocator.MIN_ALLOCATABLE || vlan > VlanPoolAllocator.MAX_ALLOCATABLE) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "VLAN " + vlan + " is reserved by the standard and cannot be allocated");
    }
    if (vlan < config.vlanPool().start() || vlan > config.vlanPool().end()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "VLAN "
              + vlan
              + " is outside pool "
              + config.vlanPool().start()
              + "-"
              + config.vlanPool().end());
    }
    if (config.excludedVlans().contains(vlan)) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "VLAN " + vlan + " is excluded by the fabric configuration");
    }
    return vlan;
  }
}
