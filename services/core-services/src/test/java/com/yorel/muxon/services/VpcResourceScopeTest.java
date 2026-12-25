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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity.RouteTargetType;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetRbacEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import com.yorel.muxon.db.repository.RouteTableEntryRepository;
import com.yorel.muxon.db.repository.RouteTableRepository;
import com.yorel.muxon.db.repository.SubnetRbacRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** What is in a VPC can be reached only through that VPC and its tenant. */
class VpcResourceScopeTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID VPC = UUID.randomUUID();
  private static final UUID ID = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();

  private final VpcRepository vpcs = mock(VpcRepository.class);
  private final VpnTunnelRepository tunnels = mock(VpnTunnelRepository.class);
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final RouteTableRepository routeTables = mock(RouteTableRepository.class);
  private final RouteTableEntryRepository entries = mock(RouteTableEntryRepository.class);
  private final SubnetRbacRepository bindings = mock(SubnetRbacRepository.class);
  private final VpcEntity vpc = new VpcEntity();

  @BeforeEach
  void setUp() {
    vpc.setId(VPC);
    when(vpcs.existsByIdAndTenantId(VPC, TENANT)).thenReturn(true);
  }

  @Test
  void aSubnetIsFoundOnlyInItsVpcAndTenant() {
    SubnetService service = new SubnetService();
    ReflectionTestUtils.setField(service, "subnetRepository", subnets);
    ReflectionTestUtils.setField(service, "vpcRepository", vpcs);
    SubnetEntity subnet = new SubnetEntity();
    subnet.setVpc(vpc);
    when(subnets.findById(ID)).thenReturn(Optional.of(subnet));

    assertSame(subnet, service.getInVpc(TENANT, VPC, ID));
    assertThrows(EntityNotFoundException.class, () -> service.getInVpc(OTHER, VPC, ID));
    assertThrows(EntityNotFoundException.class, () -> service.getInVpc(TENANT, OTHER, ID));
  }

  @Test
  void aRouteTableIsFoundOnlyInItsVpcAndTenant() {
    RouteTablesService service = routeTablesService();
    RouteTableEntity table = new RouteTableEntity();
    table.setVpc(vpc);
    when(routeTables.findById(ID)).thenReturn(Optional.of(table));

    assertSame(table, service.getInVpc(TENANT, VPC, ID));
    assertThrows(EntityNotFoundException.class, () -> service.getInVpc(OTHER, VPC, ID));
    assertThrows(EntityNotFoundException.class, () -> service.getInVpc(TENANT, OTHER, ID));
  }

  @Test
  void anEntryOfAnotherRouteTableIsNotDeleted() {
    RouteTableEntity table = new RouteTableEntity();
    table.setId(OTHER);
    table.setVpc(vpc);
    RouteTableEntryEntity entry = new RouteTableEntryEntity();
    entry.setRouteTable(table);
    when(entries.findById(ID)).thenReturn(Optional.of(entry));

    RouteTablesService service = routeTablesService();
    assertThrows(EntityNotFoundException.class, () -> service.deleteEntry(UUID.randomUUID(), ID));
    verify(entries, never()).deleteById(any());

    service.deleteEntry(OTHER, ID);
    verify(entries).deleteById(ID);
  }

  @Test
  void aRouteCannotTakeANetworkOfTheVpnTunnel() {
    RouteTableEntity table = new RouteTableEntity();
    table.setVpc(vpc);
    when(routeTables.findById(ID)).thenReturn(Optional.of(table));
    VpnTunnelEntity tunnel = new VpnTunnelEntity();
    tunnel.setRemoteCidrs(List.of("192.168.1.0/24"));
    when(tunnels.findByVpcId(VPC)).thenReturn(List.of(tunnel));
    RouteTablesService service = routeTablesService();

    assertThrows(
        IllegalStateException.class,
        () -> service.addEntry(ID, "192.168.1.0/24", RouteTargetType.INSTANCE, OTHER));
    verify(entries, never()).save(any());
    service.addEntry(ID, "192.168.2.0/24", RouteTargetType.INSTANCE, OTHER);
    verify(entries).save(any());
  }

  @Test
  void aVpcWithATunnelIsNotDeleted() {
    VpcService service = new VpcService();
    ReflectionTestUtils.setField(service, "vpcRepository", vpcs);
    ReflectionTestUtils.setField(service, "subnetRepository", subnets);
    ReflectionTestUtils.setField(service, "vpnTunnelRepository", tunnels);
    when(vpcs.findById(VPC)).thenReturn(Optional.of(vpc));
    when(tunnels.existsByVpcId(VPC)).thenReturn(true);
    assertThrows(IllegalStateException.class, () -> service.delete(VPC));
    verify(vpcs, never()).delete(any());
  }

  @Test
  void aBindingOfAnotherSubnetIsNotDeleted() {
    SubnetRbacService service = new SubnetRbacService();
    ReflectionTestUtils.setField(service, "rbacRepository", bindings);
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(OTHER);
    SubnetRbacEntity binding = new SubnetRbacEntity();
    binding.setSubnet(subnet);
    when(bindings.findById(ID)).thenReturn(Optional.of(binding));

    assertThrows(EntityNotFoundException.class, () -> service.delete(UUID.randomUUID(), ID));
    verify(bindings, never()).delete(any(SubnetRbacEntity.class));

    service.delete(OTHER, ID);
    verify(bindings).delete(binding);
  }

  private RouteTablesService routeTablesService() {
    RouteTablesService service = new RouteTablesService();
    ReflectionTestUtils.setField(service, "routeTableRepository", routeTables);
    ReflectionTestUtils.setField(service, "routeTableEntryRepository", entries);
    ReflectionTestUtils.setField(service, "vpcRepository", vpcs);
    ReflectionTestUtils.setField(service, "vpnTunnelRepository", tunnels);
    return service;
  }
}
