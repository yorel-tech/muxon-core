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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity;
import com.yorel.muxon.db.model.LoadBalancerListenerEntity;
import com.yorel.muxon.db.model.LoadBalancerTargetEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.LoadBalancerListenerRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.LoadBalancerTargetRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class LoadBalancersServiceTest {

  @Mock private LoadBalancerRepository lbRepository;
  @Mock private LoadBalancerListenerRepository listenerRepository;
  @Mock private LoadBalancerTargetRepository targetRepository;
  @Mock private VpcRepository vpcRepository;
  @Mock private SubnetRepository subnetRepository;
  @Mock private VmRepository vmRepository;
  @Mock private GatewaysService gatewaysService;
  @Mock private EdgeReconcileTriggers edgeReconcileTriggers;
  @Mock private TenantEntity tenant;
  @Mock private DatacenterEntity datacenter;
  @InjectMocks private LoadBalancersService service;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID vpcId = UUID.randomUUID();
  private final UUID lbId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final SubnetEntity subnet = new SubnetEntity();

  @BeforeEach
  void setUp() {
    lenient().when(tenant.getId()).thenReturn(tenantId);
    lenient().when(datacenter.getId()).thenReturn(datacenterId);
    VpcEntity vpc = new VpcEntity();
    vpc.setId(vpcId);
    vpc.setTenant(tenant);
    subnet.setId(UUID.randomUUID());
    subnet.setCidr("10.0.1.0/24");
    subnet.setDatacenter(datacenter);
    LoadBalancerEntity lb = new LoadBalancerEntity();
    lb.setId(lbId);
    lb.setVpc(vpc);
    lb.setSubnet(subnet);
    lenient().when(vpcRepository.findById(vpcId)).thenReturn(Optional.of(vpc));
    lenient().when(lbRepository.findById(lbId)).thenReturn(Optional.of(lb));
    lenient()
        .when(subnetRepository.findByVpcIdAndDatacenterId(vpcId, datacenterId))
        .thenReturn(List.of(subnet));
    lenient().when(listenerRepository.save(any())).thenAnswer(call -> call.getArgument(0));
    lenient().when(targetRepository.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void aNewListenerIsSavedAndSentToTheEdge() {
    LoadBalancerListenerEntity listener =
        service.addListener(tenantId, vpcId, lbId, "udp", 53, 5353);
    assertEquals("UDP", listener.getProtocol());
    verify(edgeReconcileTriggers).afterChange(vpcId);
  }

  @Test
  void aPortCanBeUsedOncePerProtocol() {
    LoadBalancerListenerEntity existing = new LoadBalancerListenerEntity();
    existing.setProtocol("TCP");
    existing.setPort(80);
    lenient()
        .when(listenerRepository.findByLoadBalancerIdOrderByPort(lbId))
        .thenReturn(List.of(existing));
    assertThrows(
        IllegalStateException.class,
        () -> service.addListener(tenantId, vpcId, lbId, "TCP", 80, 8080));
    service.addListener(tenantId, vpcId, lbId, "UDP", 80, 8080);
  }

  @Test
  void anotherTenantCannotSeeOrChangeTheLoadBalancer() {
    UUID stranger = UUID.randomUUID();
    assertThrows(EntityNotFoundException.class, () -> service.listTargets(stranger, vpcId, lbId));
    assertThrows(EntityNotFoundException.class, () -> service.delete(stranger, vpcId, lbId));
    verify(lbRepository, never()).delete(any());
  }

  @Test
  void targetsMustBeInsideTheVpc() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.addTarget(tenantId, vpcId, lbId, null, "192.168.0.5", 80, 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.addTarget(tenantId, vpcId, lbId, null, null, 80, 1));
    VmEntity elsewhere = new VmEntity();
    elsewhere.setSubnetId(UUID.randomUUID());
    UUID vmId = UUID.randomUUID();
    lenient()
        .when(vmRepository.findByIdAndTenantId(vmId, tenantId))
        .thenReturn(Optional.of(elsewhere));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.addTarget(tenantId, vpcId, lbId, vmId, null, 80, 1));

    LoadBalancerTargetEntity target =
        service.addTarget(tenantId, vpcId, lbId, null, "10.0.1.5", 80, 1);
    assertEquals("UNHEALTHY", target.getStatus());
  }
}
