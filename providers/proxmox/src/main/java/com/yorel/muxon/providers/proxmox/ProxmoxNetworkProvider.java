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
import com.yorel.muxon.providers.network.FabricValidationRequest;
import com.yorel.muxon.providers.network.FabricValidationResult;
import com.yorel.muxon.providers.network.ManagedZone;
import com.yorel.muxon.providers.network.ManagedZoneSpec;
import com.yorel.muxon.providers.network.NetworkCapabilities;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec.SubnetProviderHandle;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterInspector.InspectionResult;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Proxmox {@link NetworkProvider}: live fabric readiness plus declared capabilities.
 *
 * <p>Bound to one cluster via endpoint + credentials (resolved from the provider record by the
 * network-provider factory; instances are cached per provider UUID with a five-minute TTL so
 * rotated credentials take effect without restarts). SDN segment lifecycle runs through {@link
 * ProxmoxSubnetProvisioner} with serialized cluster apply and per-node convergence. Bridge/VLAN
 * segments validate the operator trunk and return a tagged-bridge handle; they never create host
 * VLAN interfaces.
 */
public class ProxmoxNetworkProvider implements NetworkProvider {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Long enough for an apply of another copy to run into its own time limits. */
  private static final Duration APPLY_WAIT = Duration.ofMinutes(20);

  private final String endpoint;
  private final Map<String, String> credentials;
  private final ExclusiveWork work;
  private volatile ProxmoxSubnetProvisioner provisioner;
  private volatile ProxmoxBridgeVlanProvisioner bridgeProvisioner;
  private final ProxmoxSdnApplyCoordinator applies;

  /** For reading, and for tests: applies are only kept apart within this process. */
  public ProxmoxNetworkProvider(String endpoint, Map<String, String> credentials) {
    this(endpoint, credentials, ExclusiveWork.withinProcess());
  }

  /**
   * @param work keeps applies of the cluster's SDN apart, whichever copy of Muxon makes them
   */
  public ProxmoxNetworkProvider(
      String endpoint, Map<String, String> credentials, ExclusiveWork work) {
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalArgumentException("Proxmox endpoint is required");
    }
    if (credentials == null || credentials.isEmpty()) {
      throw new IllegalArgumentException("Proxmox credentials are required");
    }
    this.endpoint = endpoint;
    this.credentials = Map.copyOf(credentials);
    this.work = work;
    this.applies =
        new ProxmoxSdnApplyCoordinator(() -> this.work.claim("sdn:" + endpoint, APPLY_WAIT));
  }

  @Override
  public String id() {
    return "proxmox-network";
  }

  @Override
  public NetworkCapabilities capabilities() {
    return new NetworkCapabilities(
        true,
        true,
        true,
        true,
        false,
        List.of("simple", "vlan", "vxlan"),
        List.of("LINUX", "OVS"),
        List.of("PROXMOX_DHCP", "EDGE_DHCP", "EXTERNAL", "NONE"));
  }

  @Override
  public CompletableFuture<String> createSubnetSegment(SubnetSpec spec) {
    return CompletableFuture.supplyAsync(
        () -> {
          if (bridgeVlan(spec)) {
            return bridgeProvisioner().provision(spec);
          }
          return provisioner().provisionSubnet(spec);
        });
  }

  @Override
  public CompletableFuture<Void> deleteSubnetSegment(String providerHandle) {
    // The executor resolves the owning provider before calling, so the handle digest (which
    // binds the provider id) is the trust anchor here; live alias ownership is re-verified
    // inside the SDN provisioner before any mutation.
    return CompletableFuture.runAsync(
        () -> {
          if (providerHandle != null && providerHandle.contains("BRIDGE_VLAN")) {
            bridgeProvisioner().delete(providerHandle, null);
            return;
          }
          provisioner().deleteSubnet(providerHandle, null);
        });
  }

  @Override
  public CompletableFuture<Void> deleteUnfinishedSegment(SubnetSpec spec) {
    // A bridge/VLAN segment has no object on the cluster.
    return bridgeVlan(spec)
        ? CompletableFuture.completedFuture(null)
        : CompletableFuture.runAsync(() -> provisioner().deleteUnfinishedSubnet(spec));
  }

  @Override
  public CompletableFuture<ManagedZone> ensureManagedZone(
      ManagedZoneSpec spec, Runnable beforeCreate) {
    return CompletableFuture.supplyAsync(() -> managedZones().ensure(spec, beforeCreate));
  }

  @Override
  public CompletableFuture<Void> deleteManagedZone(ManagedZoneSpec spec) {
    return CompletableFuture.runAsync(() -> managedZones().delete(spec));
  }

  /** The name of the zone that Muxon creates for a provider network. */
  public static String managedZoneName(UUID fabricNetworkId) {
    return ProxmoxManagedZones.zoneFor(fabricNetworkId);
  }

  private ProxmoxManagedZones managedZones() {
    return new ProxmoxManagedZones(
        new ProxmoxApiClient(endpoint, credentials),
        applies,
        Duration.ofMinutes(3),
        duration -> Thread.sleep(duration.toMillis()));
  }

  @Override
  public CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(NicAttachmentRef ref) {
    return CompletableFuture.supplyAsync(
        () -> {
          if (ref != null && ref.providerHandle() != null && !ref.providerHandle().isBlank()) {
            SubnetProviderHandle handle =
                SubnetProviderHandleCodec.decode(ref.providerHandle(), null);
            if ("SDN".equalsIgnoreCase(handle.mode()) && handle.vnet() != null) {
              return ResolvedNicAttachment.vnet(handle.vnet());
            }
          }
          return bridgeProvisioner().resolve(ref);
        });
  }

  private static boolean bridgeVlan(SubnetSpec spec) {
    if (spec == null || spec.fabricConfig() == null) {
      return false;
    }
    Object mode = spec.fabricConfig().get("realizationMode");
    return mode != null && "BRIDGE_VLAN".equalsIgnoreCase(mode.toString().trim());
  }

  @Override
  public CompletableFuture<FabricValidationResult> validateFabric(FabricValidationRequest request) {
    return validateFabricDetailed(request).thenApply(ProxmoxNetworkProvider::toValidationResult);
  }

  /**
   * Full readiness evaluation: usable flag, errors, warnings, and per-node diagnostics (no
   * secrets). Backs {@link #validateFabric} and the admin readiness output.
   */
  public CompletableFuture<ProxmoxReadinessReport> validateFabricDetailed(
      FabricValidationRequest request) {
    if (request == null) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("FabricValidationRequest is required"));
    }
    return CompletableFuture.supplyAsync(
        () -> {
          FabricNetworkConfig config;
          try {
            config = parseConfig(request.fabricConfig());
          } catch (FabricConfigException | IllegalStateException e) {
            return ProxmoxReadinessReport.failed(
                List.of("fabric config invalid: " + e.getMessage()), List.of(), List.of());
          }
          List<String> crossErrors = crossCheckExternalId(config, request.externalId());
          InspectionResult inspection;
          try {
            inspection =
                new ProxmoxClusterInspector(new ProxmoxApiClient(endpoint, credentials))
                    .inspect(
                        request.eligibleNodeNames() == null
                            ? Set.of()
                            : new java.util.HashSet<>(request.eligibleNodeNames()));
          } catch (ProxmoxApiException e) {
            List<String> errors = new ArrayList<>(crossErrors);
            errors.add("cluster unreachable: " + e.getMessage());
            return ProxmoxReadinessReport.failed(errors, List.of(), List.of());
          }
          // Edge availability is unknown at provider scope; subnet activation enforces it.
          ProxmoxReadinessReport report =
              ProxmoxFabricReadiness.evaluate(
                  config, request.eligibleNodeNames(), inspection, null);
          if (crossErrors.isEmpty()) {
            return report;
          }
          List<String> errors = new ArrayList<>(crossErrors);
          errors.addAll(report.errors());
          return ProxmoxReadinessReport.failed(errors, report.warnings(), report.nodes());
        });
  }

  private ProxmoxBridgeVlanProvisioner bridgeProvisioner() {
    ProxmoxBridgeVlanProvisioner current = bridgeProvisioner;
    if (current != null) {
      return current;
    }
    synchronized (this) {
      if (bridgeProvisioner == null) {
        ProxmoxApiClient client = new ProxmoxApiClient(endpoint, credentials);
        // Edge availability is unknown until the edge group lands; EDGE_DHCP therefore
        // fails closed at activation instead of provisioning a subnet with no DHCP.
        bridgeProvisioner =
            new ProxmoxBridgeVlanProvisioner(new ProxmoxClusterInspector(client), null);
      }
      return bridgeProvisioner;
    }
  }

  private ProxmoxSubnetProvisioner provisioner() {
    ProxmoxSubnetProvisioner current = provisioner;
    if (current != null) {
      return current;
    }
    synchronized (this) {
      if (provisioner == null) {
        ProxmoxApiClient client = new ProxmoxApiClient(endpoint, credentials);
        provisioner =
            new ProxmoxSubnetProvisioner(
                new ProxmoxSdnAdmin(client),
                new ProxmoxNetworkDiscovery(client),
                new ProxmoxTaskPoller(client),
                applies,
                null,
                null,
                null,
                null);
      }
      return provisioner;
    }
  }

  private FabricNetworkConfig parseConfig(Map<String, Object> fabricConfig) {
    String json;
    try {
      json = MAPPER.writeValueAsString(fabricConfig == null ? Map.of() : fabricConfig);
    } catch (JacksonException e) {
      throw new IllegalStateException("Unable to serialize fabric config for validation", e);
    }
    return FabricNetworkConfigCodec.parse(json);
  }

  private List<String> crossCheckExternalId(FabricNetworkConfig config, String externalId) {
    if (externalId == null || externalId.isBlank()) {
      return List.of();
    }
    String expected =
        config instanceof FabricNetworkConfig.Sdn sdn
            ? sdn.zoneId()
            : ((FabricNetworkConfig.BridgeVlan) config).bridge();
    if (externalId.equals(expected)) {
      return List.of();
    }
    return List.of(
        "fabric externalId '"
            + externalId
            + "' does not match the configured "
            + (config instanceof FabricNetworkConfig.Sdn ? "SDN zoneId" : "bridge")
            + " '"
            + expected
            + "'");
  }

  private static FabricValidationResult toValidationResult(ProxmoxReadinessReport report) {
    List<FabricValidationResult.FabricNodeStatus> nodes =
        report.nodes().stream()
            .map(
                node ->
                    new FabricValidationResult.FabricNodeStatus(
                        node.node(), node.present(), node.detail()))
            .toList();
    if (report.usable()) {
      return FabricValidationResult.ok(nodes);
    }
    return FabricValidationResult.failed(report.errors(), nodes);
  }
}
