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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.DatacenterNetworkCapabilitiesEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.TenantNetworkPolicyEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.model.VpcEntity.VpcStatus;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import com.yorel.muxon.db.repository.DatacenterNetworkCapabilitiesRepository;
import com.yorel.muxon.db.repository.RouteTableEntryRepository;
import com.yorel.muxon.db.repository.RouteTableRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.TenantNetworkPolicyRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.services.VpnTunnelsService.Settings;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class VpnTunnelsServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID VPC = UUID.randomUUID();
  private static final UUID DATACENTER = UUID.randomUUID();
  private static final UUID FLOATING_IP = UUID.randomUUID();
  private static final String KEY = "a-key-with-twenty-characters";

  private final VpnTunnelRepository tunnels = mock(VpnTunnelRepository.class);
  private final VpcRepository vpcs = mock(VpcRepository.class);
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final RouteTableRepository routeTables = mock(RouteTableRepository.class);
  private final RouteTableEntryRepository entries = mock(RouteTableEntryRepository.class);
  private final TenantNetworkPolicyRepository policies = mock(TenantNetworkPolicyRepository.class);
  private final DatacenterNetworkCapabilitiesRepository capabilities =
      mock(DatacenterNetworkCapabilitiesRepository.class);
  private final GatewaysService gateways = mock(GatewaysService.class);
  private final EdgeReconcileTriggers triggers = mock(EdgeReconcileTriggers.class);
  private final VpnTunnelsService service =
      new VpnTunnelsService(
          tunnels, vpcs, subnets, routeTables, entries, policies, capabilities, gateways, triggers);

  private final VpcEntity vpc = new VpcEntity();
  private final SubnetEntity subnet = new SubnetEntity();
  private final TenantNetworkPolicyEntity policy = new TenantNetworkPolicyEntity();
  private final DatacenterNetworkCapabilitiesEntity datacenterCapabilities =
      new DatacenterNetworkCapabilitiesEntity();

  @BeforeEach
  void setUp() {
    TenantEntity tenant = mock(TenantEntity.class);
    when(tenant.getId()).thenReturn(TENANT);
    vpc.setId(VPC);
    vpc.setTenant(tenant);
    vpc.setCidr("10.0.0.0/16");
    vpc.setStatus(VpcStatus.ACTIVE);
    when(vpcs.findById(VPC)).thenReturn(Optional.of(vpc));
    DatacenterEntity datacenter = mock(DatacenterEntity.class);
    when(datacenter.getId()).thenReturn(DATACENTER);
    FloatingIpEntity floatingIp = new FloatingIpEntity();
    floatingIp.setId(FLOATING_IP);
    floatingIp.setDatacenter(datacenter);
    floatingIp.setIpAddress("203.0.113.11");
    when(gateways.getFloatingIp(TENANT, FLOATING_IP)).thenReturn(floatingIp);
    policy.setVpnAllowed(true);
    when(policies.findByTenantId(TENANT)).thenReturn(Optional.of(policy));
    datacenterCapabilities.setVpnSupported(true);
    when(capabilities.findByDatacenterId(DATACENTER))
        .thenReturn(Optional.of(datacenterCapabilities));
    subnet.setStatus(SubnetStatus.ACTIVE);
    when(subnets.findByVpcIdAndDatacenterId(VPC, DATACENTER)).thenReturn(List.of(subnet));
    when(tunnels.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void aNewTunnelWaitsForTheEdgeNode() {
    VpnTunnelEntity tunnel = create("198.51.100.2", KEY, "192.168.2.0/24", "192.168.1.0/24");

    assertEquals("PENDING", tunnel.getStatus());
    assertEquals("UNKNOWN", tunnel.getConnectionState());
    assertEquals(List.of("192.168.1.0/24", "192.168.2.0/24"), tunnel.getRemoteCidrs());
    assertNull(tunnel.getPeerId());
    verify(gateways).requireUnusedFloatingIp(TENANT, DATACENTER, FLOATING_IP);
    verify(triggers).afterChange(VPC);
  }

  @Test
  void theTenantPolicyAndTheDatacenterMustBothAllowVpn() {
    policy.setVpnAllowed(false);
    assertRefused(403, "198.51.100.2", "192.168.1.0/24");
    policy.setVpnAllowed(true);
    datacenterCapabilities.setVpnSupported(false);
    assertRefused(422, "198.51.100.2", "192.168.1.0/24");
    when(policies.findByTenantId(TENANT)).thenReturn(Optional.empty());
    assertRefused(403, "198.51.100.2", "192.168.1.0/24");
    verify(tunnels, never()).save(any());
  }

  @Test
  void aVpcHasOneTunnelAndNeedsASubnetInTheDatacenter() {
    when(tunnels.existsByVpcId(VPC)).thenReturn(true);
    assertRefused(409, "198.51.100.2", "192.168.1.0/24");
    subnet.setStatus(SubnetStatus.DELETING);
    assertRefused(422, "198.51.100.2", "192.168.1.0/24");
    vpc.setStatus(VpcStatus.DELETING);
    assertRefused(409, "198.51.100.2", "192.168.1.0/24");
  }

  @Test
  void remoteNetworksMustBeCleanAndSeparate() {
    assertRefused(422, "198.51.100.2", "10.0.5.0/24");
    assertRefused(422, "198.51.100.2", "10.0.0.0/8");
    assertRefused(422, "198.51.100.2", "0.0.0.0/0");
    assertRefused(422, "198.51.100.2", "192.168.1.5/24");
    assertRefused(422, "198.51.100.2", "192.168.0.0/16", "192.168.1.0/24");
    assertThrows(
        IllegalArgumentException.class, () -> create("198.51.100.2", KEY, "192.168.1.0/24 drop"));
    assertThrows(IllegalArgumentException.class, () -> create("198.51.100.2", KEY));
  }

  @Test
  void aDestinationCannotAlsoBeInARouteTable() {
    RouteTableEntity table = new RouteTableEntity();
    table.setId(UUID.randomUUID());
    RouteTableEntryEntity entry = new RouteTableEntryEntity();
    entry.setDestinationCidr("192.168.1.0/24");
    when(routeTables.findByVpcId(VPC)).thenReturn(List.of(table));
    when(entries.findByRouteTableId(table.getId())).thenReturn(List.of(entry));
    assertRefused(409, "198.51.100.2", "192.168.1.0/24");
  }

  @Test
  void thePeerMustBeAnotherMachine() {
    for (String address : List.of("203.0.113.11", "127.0.0.1", "0.0.0.0", "224.0.0.5")) {
      assertRefused(422, address, "192.168.1.0/24");
    }
    assertThrows(
        IllegalArgumentException.class, () -> create("vpn.example.net", KEY, "192.168.1.0/24"));
  }

  @Test
  void aWeakOrUnprintableKeyIsRefusedWithoutRepeatingIt() {
    for (String key : new String[] {null, "short", "twenty characters and spaces", KEY + "\n"}) {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class, () -> create("198.51.100.2", key, "192.168.1.0/24"));
      assertFalse(key != null && error.getMessage().contains(key));
    }
    assertFalse(new Settings("n", "p", null, null, KEY).toString().contains(KEY));
  }

  @Test
  void onlyRealChangesAreSentToTheEdgeNode() {
    VpnTunnelEntity tunnel = saved();
    tunnel.setStatus("ACTIVE");
    tunnel.setConnectionState("UP");

    service.update(TENANT, VPC, tunnel.getId(), new Settings("new", null, null, null, KEY));
    assertEquals("new", tunnel.getName());
    assertEquals("ACTIVE", tunnel.getStatus());
    assertEquals(1, tunnel.getPreSharedKeyVersion());
    verify(triggers, never()).afterChange(any());

    service.update(TENANT, VPC, tunnel.getId(), new Settings(null, null, null, null, KEY + "2"));
    assertEquals(2, tunnel.getPreSharedKeyVersion());
    assertEquals("PENDING", tunnel.getStatus());
    assertEquals("UNKNOWN", tunnel.getConnectionState());
    verify(triggers).afterChange(VPC);
  }

  @Test
  void anEmptyPeerIdMeansTheAddressAgain() {
    VpnTunnelEntity tunnel = saved();
    service.update(TENANT, VPC, tunnel.getId(), new Settings(null, null, "10.9.9.9", null, null));
    assertEquals("10.9.9.9", tunnel.getPeerId());
    service.update(TENANT, VPC, tunnel.getId(), new Settings(null, null, "", null, null));
    assertNull(tunnel.getPeerId());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.update(
                TENANT, VPC, tunnel.getId(), new Settings(null, null, "%any", null, null)));
  }

  @Test
  void anotherTenantCannotReachTheTunnel() {
    VpnTunnelEntity tunnel = saved();
    UUID stranger = UUID.randomUUID();
    assertThrows(EntityNotFoundException.class, () -> service.list(stranger, VPC));
    assertThrows(
        EntityNotFoundException.class, () -> service.delete(stranger, VPC, tunnel.getId()));
    VpcEntity other = new VpcEntity();
    other.setId(UUID.randomUUID());
    other.setTenant(vpc.getTenant());
    when(vpcs.findById(other.getId())).thenReturn(Optional.of(other));
    assertThrows(
        EntityNotFoundException.class, () -> service.get(TENANT, other.getId(), tunnel.getId()));
    verify(tunnels, never()).delete(any());
  }

  @Test
  void aDeletedTunnelIsRemovedFromTheEdgeNode() {
    VpnTunnelEntity tunnel = saved();
    service.delete(TENANT, VPC, tunnel.getId());
    verify(tunnels).delete(tunnel);
    verify(triggers).afterChange(VPC);
  }

  private void assertRefused(int status, String peer, String... remote) {
    ResponseStatusException error =
        assertThrows(ResponseStatusException.class, () -> create(peer, KEY, remote));
    assertEquals(status, error.getStatusCode().value(), error.getReason());
  }

  private VpnTunnelEntity create(String peer, String key, String... remote) {
    return service.create(
        TENANT, VPC, FLOATING_IP, new Settings("office", peer, null, List.of(remote), key));
  }

  private VpnTunnelEntity saved() {
    VpnTunnelEntity tunnel = new VpnTunnelEntity();
    tunnel.setId(UUID.randomUUID());
    tunnel.setVpc(vpc);
    tunnel.setFloatingIp(gateways.getFloatingIp(TENANT, FLOATING_IP));
    tunnel.setName("office");
    tunnel.setPeerAddress("198.51.100.2");
    tunnel.setRemoteCidrs(List.of("192.168.1.0/24"));
    tunnel.setPreSharedKey(KEY);
    when(tunnels.findById(tunnel.getId())).thenReturn(Optional.of(tunnel));
    return tunnel;
  }
}
