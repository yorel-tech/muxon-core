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
package com.yorel.muxon.edge;

import com.yorel.muxon.providers.network.EdgeApplyResult;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import com.yorel.muxon.providers.network.Ipv4;
import com.yorel.muxon.providers.network.VpnPeerId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Desired-state apply for one edge appliance.
 *
 * <p>Untrusted callers and stale generations return before nftables or routing commands run.
 * Repeating the active generation is a no-op. Rollback re-installs the previous generation.
 */
public final class EdgeAgentService {

  private final EdgeIdentityGate identities;
  private final GenerationStore store;
  private final NftablesApplicator nftables;
  private final DataplaneApplicator dataplane;
  private final EdgeLinks links;
  private final VpnApplicator vpn;

  EdgeAgentService(
      EdgeIdentityGate identities,
      GenerationStore store,
      NftablesApplicator nftables,
      DataplaneApplicator dataplane,
      EdgeLinks links,
      VpnApplicator vpn) {
    this.identities = identities;
    this.store = store;
    this.nftables = nftables;
    this.dataplane = dataplane;
    this.links = links;
    this.vpn = vpn;
  }

  public String health(String commonName) {
    identities.requireTrusted(commonName);
    return "SERVING";
  }

  public void validate(String commonName, EdgeDesiredState state) {
    identities.requireTrusted(commonName);
    requireShape(state);
    nftables.check(script(store.preview(state)));
  }

  /** Reinstalls every saved VPC after the agent or its machine restarted. */
  public synchronized void restore() {
    List<EdgeDesiredState> active = store.active();
    if (active.isEmpty()) {
      return;
    }
    for (EdgeDesiredState state : active) {
      links.prepare(state);
      dataplane.apply(DataplaneRenderer.render(state, store.table(state.vpcId())));
    }
    nftables.apply(script(active));
    if (VpnApplicator.used(active)) {
      vpn.apply(active, store::table);
    }
  }

  public synchronized EdgeApplyResult apply(String commonName, EdgeDesiredState state) {
    identities.requireTrusted(commonName);
    requireShape(state);
    long current = store.generation(state.vpcId());
    if (state.generation() < current) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.STALE_GENERATION,
          "generation " + state.generation() + " is older than active generation " + current);
    }
    if (state.generation() == current) {
      return new EdgeApplyResult(
          state.vpcId(), state.edgeNodeId(), current, false, "generation already active");
    }
    List<EdgeDesiredState> snapshot = store.preview(state);
    install(snapshot, state);
    store.commit(state);
    return new EdgeApplyResult(
        state.vpcId(), state.edgeNodeId(), state.generation(), true, "applied");
  }

  public long observe(String commonName, UUID vpcId) {
    identities.requireTrusted(commonName);
    if (vpcId == null) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "vpcId is required");
    }
    return store.generation(vpcId);
  }

  /** Live state of every tunnel. Tunnels that strongSwan lost are loaded again first. */
  public synchronized List<EdgeTunnelState> observeTunnels(String commonName) {
    identities.requireTrusted(commonName);
    List<EdgeDesiredState> active = store.active();
    if (!VpnApplicator.used(active)) {
      return List.of();
    }
    vpn.repair(active, store::table);
    return vpn.observe(active);
  }

  public synchronized EdgeApplyResult rollback(String commonName, UUID vpcId) {
    identities.requireTrusted(commonName);
    EdgeDesiredState restored = store.previous(vpcId);
    if (restored == null) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "no previous generation for " + vpcId);
    }
    install(store.preview(restored), restored);
    store.commitRollback(vpcId);
    return new EdgeApplyResult(
        vpcId, restored.edgeNodeId(), restored.generation(), true, "rolled back");
  }

  private void install(List<EdgeDesiredState> snapshot, EdgeDesiredState changed) {
    String script = script(snapshot);
    nftables.check(script);
    EdgeDesiredState current = store.current(changed.vpcId());
    boolean tunnelsChanged = !VpnRenderer.tunnels(changed).equals(VpnRenderer.tunnels(current));
    if (tunnelsChanged) {
      vpn.check();
    }
    int table = store.table(changed.vpcId());
    links.prepare(changed);
    dataplane.apply(DataplaneRenderer.render(changed, table));
    nftables.apply(script);
    if (tunnelsChanged) {
      vpn.apply(snapshot, store::table);
    }
    dataplane.apply(DataplaneRenderer.cleanup(current, changed, table));
  }

  private String script(List<EdgeDesiredState> states) {
    return NftablesRenderer.render(states, store::table);
  }

  private static void requireShape(EdgeDesiredState state) {
    if (state == null || state.vpcId() == null || state.edgeNodeId() == null) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "desired state requires vpcId and edgeNodeId");
    }
    if (state.generation() < 1) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "generation must be >= 1");
    }
    if (state.digest() != null && !state.digest().equals(EdgeDesiredState.computeDigest(state))) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "desired-state digest does not match content");
    }
    for (EdgeDesiredState.EdgeSubnetAttachment subnet : state.subnets()) {
      if (subnet.subnetId() == null || subnet.cidr() == null || subnet.gatewayIp() == null) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "subnet attachment is incomplete");
      }
    }
    requireIpv4(state);
    requireTunnels(state);
  }

  /** These values become part of the strongSwan configuration. */
  private static void requireTunnels(EdgeDesiredState state) {
    if (state.vpnTunnels().size() > 1) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "this agent supports one VPN tunnel per VPC");
    }
    for (EdgeDesiredState.EdgeVpnTunnel tunnel : state.vpnTunnels()) {
      if (tunnel.tunnelId() == null
          || tunnel.localCidrs().isEmpty()
          || tunnel.remoteCidrs().isEmpty()
          || tunnel.psk() == null
          || tunnel.psk().isEmpty()) {
        throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "VPN tunnel is incomplete");
      }
      if (!VpnPeerId.isValid(tunnel.peerId())) {
        throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "VPN peer id is not valid");
      }
    }
  }

  /** Every address becomes part of a firewall script or a command, so only plain IPv4 may pass. */
  private static void requireIpv4(EdgeDesiredState state) {
    List<String> addresses = new ArrayList<>();
    List<String> cidrs = new ArrayList<>();
    for (EdgeDesiredState.EdgeSubnetAttachment subnet : state.subnets()) {
      cidrs.add(subnet.cidr());
      addresses.add(subnet.gatewayIp());
    }
    state.routes().forEach(route -> cidrs.add(route.destinationCidr()));
    for (EdgeDesiredState.EdgeFloatingIp floating : state.floatingIps()) {
      addresses.add(floating.publicIp());
      addresses.add(floating.privateIp());
    }
    for (EdgeDesiredState.EdgeNatGateway nat : state.natGateways()) {
      addresses.add(nat.floatingIp());
      cidrs.addAll(nat.sourceCidrs());
    }
    for (EdgeDesiredState.EdgeLoadBalancer lb : state.loadBalancers()) {
      addresses.add(lb.frontendIp());
      lb.listeners()
          .forEach(
              listener -> listener.targets().forEach(target -> addresses.add(target.ipAddress())));
    }
    for (EdgeDesiredState.EdgeVpnTunnel tunnel : state.vpnTunnels()) {
      addresses.add(tunnel.localIp());
      addresses.add(tunnel.peerIp());
      cidrs.addAll(tunnel.localCidrs());
      cidrs.addAll(tunnel.remoteCidrs());
    }
    if (state.uplink() != null && state.uplink().nextHop() != null) {
      addresses.add(state.uplink().nextHop());
    }
    for (String address : addresses) {
      if (!Ipv4.isAddress(address)) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "not an IPv4 address: " + address);
      }
    }
    for (String cidr : cidrs) {
      if (!Ipv4.isCidr(cidr)) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "not an IPv4 CIDR: " + cidr);
      }
    }
  }
}
