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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.InternetGatewayEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity.LbScheme;
import com.yorel.muxon.db.model.LoadBalancerListenerEntity;
import com.yorel.muxon.db.model.LoadBalancerTargetEntity;
import com.yorel.muxon.db.model.NatGatewayEntity;
import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity.RouteTargetType;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.InternetGatewayRepository;
import com.yorel.muxon.db.repository.LoadBalancerListenerRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.LoadBalancerTargetRepository;
import com.yorel.muxon.db.repository.NatGatewayRepository;
import com.yorel.muxon.db.repository.RouteTableEntryRepository;
import com.yorel.muxon.db.repository.RouteTableRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.FloatingAssociation;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.worker.edge.EdgeVpcLoader.Demand;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** One VPC with a public subnet on the main table and a private subnet on its own table. */
class EdgeVpcLoaderTest {

  private final UUID vpcId = UUID.randomUUID();
  private final DatacenterEntity datacenter = mock(DatacenterEntity.class);
  private final UUID datacenterId = UUID.randomUUID();
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final RouteTableRepository tables = mock(RouteTableRepository.class);
  private final RouteTableEntryRepository entries = mock(RouteTableEntryRepository.class);
  private final InternetGatewayRepository internetGateways = mock(InternetGatewayRepository.class);
  private final NatGatewayRepository nats = mock(NatGatewayRepository.class);
  private final FloatingIpRepository floatingIps = mock(FloatingIpRepository.class);
  private final LoadBalancerRepository balancers = mock(LoadBalancerRepository.class);
  private final LoadBalancerListenerRepository listeners =
      mock(LoadBalancerListenerRepository.class);
  private final LoadBalancerTargetRepository targets = mock(LoadBalancerTargetRepository.class);
  private final VpnTunnelRepository tunnels = mock(VpnTunnelRepository.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final EdgeVpcLoader loader =
      new EdgeVpcLoader(
          subnets,
          tables,
          entries,
          internetGateways,
          nats,
          floatingIps,
          balancers,
          listeners,
          targets,
          tunnels,
          vms);

  private final RouteTableEntity mainTable = table();
  private final RouteTableEntity privateTable = table();
  private final SubnetEntity publicSubnet = subnet("10.0.1.0/24", null);
  private final SubnetEntity privateSubnet = subnet("10.0.2.0/24", privateTable);

  @BeforeEach
  void setUp() {
    when(datacenter.getId()).thenReturn(datacenterId);
    when(subnets.findByVpcIdAndDatacenterId(vpcId, datacenterId))
        .thenReturn(List.of(publicSubnet, privateSubnet));
    when(tables.findByVpcIdAndIsMain(vpcId, true)).thenReturn(Optional.of(mainTable));
    when(internetGateways.findByVpcId(vpcId)).thenReturn(Optional.empty());
    when(vms.findById(any())).thenReturn(Optional.empty());
  }

  @Test
  void aVpcWithoutGatewaysDoesNotNeedAnEdgeNode() {
    assertFalse(loader.load(vpcId, datacenterId).needsEdge());
  }

  @Test
  void internetAndNatGatewayShareTheUplinkAndOnlyPrivateSubnetsUseNat() {
    InternetGatewayEntity gateway = internetGateway();
    NatGatewayEntity nat = natGateway();
    route(mainTable, "0.0.0.0/0", RouteTargetType.INTERNET_GATEWAY, gateway.getId());
    route(privateTable, "0.0.0.0/0", RouteTargetType.NAT_GATEWAY, nat.getId());

    Demand demand = loader.load(vpcId, datacenterId);

    assertTrue(demand.needsEdge());
    assertEquals(List.of(new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", null)), demand.routes());
    assertEquals(List.of("10.0.2.0/24"), demand.natGateways().get(0).sourceCidrs());
  }

  @Test
  void aRouteToADeletedGatewayIsLeftOut() {
    route(mainTable, "0.0.0.0/0", RouteTargetType.INTERNET_GATEWAY, UUID.randomUUID());
    assertEquals(List.of(), loader.load(vpcId, datacenterId).routes());
  }

  @Test
  void subnetsThatDisagreeAboutADestinationAreAnError() {
    InternetGatewayEntity gateway = internetGateway();
    VmEntity router = vm(VmStatus.ACTIVE, publicSubnet, "10.0.1.7");
    route(mainTable, "172.16.0.0/16", RouteTargetType.INTERNET_GATEWAY, gateway.getId());
    route(privateTable, "172.16.0.0/16", RouteTargetType.INSTANCE, router.getId());
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> loader.load(vpcId, datacenterId));
    assertTrue(error.getMessage().contains("172.16.0.0/16"));
  }

  @Test
  void aFloatingIpUsesTheVmAddressUnlessAValidOneWasGiven() {
    VmEntity vm = vm(VmStatus.ACTIVE, publicSubnet, "fd00::5", "10.0.1.5");
    FloatingIpEntity floating = floatingIp("203.0.113.5");
    floating.setAssociatedVmId(vm.getId());
    when(floatingIps.findAssociatedInVpc(vpcId, datacenterId)).thenReturn(List.of(floating));

    assertEquals("10.0.1.5", onlyAssociation().privateIp());
    floating.setAssociatedPrivateIp("10.0.1.6");
    assertEquals("10.0.1.6", onlyAssociation().privateIp());
    floating.setAssociatedPrivateIp("10.0.1.6 drop");
    assertEquals("10.0.1.5", onlyAssociation().privateIp());
    vm.setStatus(VmStatus.DELETED);
    assertEquals(List.of(), loader.load(vpcId, datacenterId).floatingIps());
  }

  @Test
  void aLoadBalancerIsReadyWithAListenerAndOnlyRunningTargetsGetTraffic() {
    LoadBalancerEntity balancer = new LoadBalancerEntity();
    balancer.setId(UUID.randomUUID());
    balancer.setSubnet(publicSubnet);
    balancer.setScheme(LbScheme.INTERNET_FACING);
    balancer.setFloatingIp(floatingIp("203.0.113.9"));
    when(balancers.findByVpcId(vpcId)).thenReturn(List.of(balancer));
    assertEquals(List.of(balancer.getId()), loader.load(vpcId, datacenterId).notReady());

    LoadBalancerListenerEntity listener = new LoadBalancerListenerEntity();
    listener.setPort(80);
    listener.setTargetPort(8080);
    when(listeners.findByLoadBalancerIdOrderByPort(balancer.getId())).thenReturn(List.of(listener));
    LoadBalancerTargetEntity running =
        target(vm(VmStatus.ACTIVE, publicSubnet, "10.0.1.5").getId());
    LoadBalancerTargetEntity stopped =
        target(vm(VmStatus.STOPPED, privateSubnet, "10.0.2.5").getId());
    when(targets.findByLoadBalancerIdOrderByCreatedAt(balancer.getId()))
        .thenReturn(List.of(running, stopped));

    Demand demand = loader.load(vpcId, datacenterId);

    assertEquals(List.of(), demand.notReady());
    var members = demand.loadBalancers().get(0).listeners().get(0).targets();
    assertEquals(1, members.size());
    assertEquals("10.0.1.5", members.get(0).ipAddress());
    assertEquals("HEALTHY", demand.targetHealth().get(running.getId()));
    assertEquals("UNHEALTHY", demand.targetHealth().get(stopped.getId()));
  }

  @Test
  void aVpnTunnelIsServedOnlyInTheDatacenterOfItsFloatingIp() {
    FloatingIpEntity floating = floatingIp("203.0.113.11");
    floating.setDatacenter(datacenter);
    VpcEntity vpc = new VpcEntity();
    vpc.setCidr("10.0.0.0/16");
    VpnTunnelEntity tunnel = new VpnTunnelEntity();
    tunnel.setId(UUID.randomUUID());
    tunnel.setVpc(vpc);
    tunnel.setFloatingIp(floating);
    tunnel.setPeerAddress("198.51.100.2");
    tunnel.setRemoteCidrs(List.of("192.168.1.0/24"));
    tunnel.setPreSharedKey("a-key-with-twenty-characters");
    when(tunnels.findByVpcId(vpcId)).thenReturn(List.of(tunnel));

    Demand demand = loader.load(vpcId, datacenterId);

    assertTrue(demand.needsEdge());
    var sent = demand.vpnTunnels().get(0);
    assertEquals("203.0.113.11", sent.localIp());
    assertEquals(List.of("10.0.0.0/16"), sent.localCidrs());
    assertEquals(List.of("192.168.1.0/24"), sent.remoteCidrs());
    assertEquals("198.51.100.2", sent.peerId());
    assertEquals("a-key-with-twenty-characters", sent.psk());
    tunnel.setPeerId("branch.example.net");
    assertEquals(
        "branch.example.net", loader.load(vpcId, datacenterId).vpnTunnels().get(0).peerId());
    assertFalse(loader.load(vpcId, UUID.randomUUID()).needsEdge());
  }

  @Test
  void theFirstHostIsTheGatewayUnlessConfigured() {
    assertEquals("10.0.1.1", EdgeVpcLoader.gatewayIp(publicSubnet));
    publicSubnet.setGatewayIp("10.0.1.254");
    assertEquals("10.0.1.254", EdgeVpcLoader.gatewayIp(publicSubnet));
  }

  private FloatingAssociation onlyAssociation() {
    return loader.load(vpcId, datacenterId).floatingIps().get(0);
  }

  private SubnetEntity subnet(String cidr, RouteTableEntity table) {
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setCidr(cidr);
    subnet.setDatacenter(datacenter);
    subnet.setStatus(SubnetStatus.ACTIVE);
    subnet.setRouteTable(table);
    return subnet;
  }

  private static RouteTableEntity table() {
    RouteTableEntity table = new RouteTableEntity();
    table.setId(UUID.randomUUID());
    return table;
  }

  private void route(RouteTableEntity table, String cidr, RouteTargetType type, UUID target) {
    RouteTableEntryEntity entry = new RouteTableEntryEntity();
    entry.setDestinationCidr(cidr);
    entry.setTargetType(type);
    entry.setTargetId(target);
    when(entries.findByRouteTableId(table.getId())).thenReturn(List.of(entry));
  }

  private InternetGatewayEntity internetGateway() {
    InternetGatewayEntity gateway = new InternetGatewayEntity();
    gateway.setId(UUID.randomUUID());
    when(internetGateways.findByVpcId(vpcId)).thenReturn(Optional.of(gateway));
    return gateway;
  }

  private NatGatewayEntity natGateway() {
    NatGatewayEntity nat = new NatGatewayEntity();
    nat.setId(UUID.randomUUID());
    nat.setSubnet(publicSubnet);
    nat.setFloatingIp(floatingIp("203.0.113.6"));
    when(nats.findByVpcId(vpcId)).thenReturn(List.of(nat));
    return nat;
  }

  private static FloatingIpEntity floatingIp(String address) {
    FloatingIpEntity floating = new FloatingIpEntity();
    floating.setId(UUID.randomUUID());
    floating.setIpAddress(address);
    return floating;
  }

  private VmEntity vm(VmStatus status, SubnetEntity subnet, String... addresses) {
    VmEntity vm = new VmEntity();
    vm.setId(UUID.randomUUID());
    vm.setStatus(status);
    vm.setSubnetId(subnet.getId());
    vm.setIpAddresses(List.of(addresses));
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    return vm;
  }

  private static LoadBalancerTargetEntity target(UUID vmId) {
    LoadBalancerTargetEntity target = new LoadBalancerTargetEntity();
    target.setId(UUID.randomUUID());
    target.setVmId(vmId);
    target.setPort(8080);
    return target;
  }
}
