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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.PublicIpPoolEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.NatGatewayRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.events.FloatingIpChangedEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

/** Allocating and releasing a floating IP is announced, so that its use can be recorded. */
class GatewaysServiceFloatingIpEventTest {

  private final FloatingIpRepository floatingIps = mock(FloatingIpRepository.class);
  private final PublicIpPoolsService pools = mock(PublicIpPoolsService.class);
  private final TenantRepository tenants = mock(TenantRepository.class);
  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final List<Object> published = new ArrayList<>();
  private final GatewaysService service = new GatewaysService();

  @Test
  void allocateAndReleaseAreAnnounced() {
    ApplicationEventPublisher publisher = published::add;
    ReflectionTestUtils.setField(service, "floatingIpRepository", floatingIps);
    ReflectionTestUtils.setField(service, "poolsService", pools);
    ReflectionTestUtils.setField(service, "tenantRepository", tenants);
    ReflectionTestUtils.setField(service, "datacenterRepository", datacenters);
    ReflectionTestUtils.setField(service, "natRepository", mock(NatGatewayRepository.class));
    ReflectionTestUtils.setField(
        service, "loadBalancerRepository", mock(LoadBalancerRepository.class));
    ReflectionTestUtils.setField(service, "vpnTunnelRepository", mock(VpnTunnelRepository.class));
    ReflectionTestUtils.setField(service, "eventPublisher", publisher);
    TenantEntity tenant = new TenantEntity();
    tenant.setId(UUID.randomUUID());
    DatacenterEntity datacenter = new DatacenterEntity();
    datacenter.setId(UUID.randomUUID());
    PublicIpPoolEntity pool = new PublicIpPoolEntity();
    pool.setId(UUID.randomUUID());
    pool.setCidr("203.0.113.0/24");
    pool.setStatus("ACTIVE");
    pool.setTotalIps(254);
    when(tenants.findById(tenant.getId())).thenReturn(Optional.of(tenant));
    when(datacenters.findById(datacenter.getId())).thenReturn(Optional.of(datacenter));
    when(pools.listByDatacenter(datacenter.getId())).thenReturn(List.of(pool));
    when(pools.takeAddress(pool.getId())).thenReturn(Optional.of("203.0.113.1"));
    UUID id = UUID.randomUUID();
    when(floatingIps.save(any()))
        .thenAnswer(
            call -> {
              FloatingIpEntity saved = call.getArgument(0);
              saved.setId(id);
              return saved;
            });

    FloatingIpEntity ip = service.allocateFloatingIp(tenant.getId(), datacenter.getId());
    when(floatingIps.findById(id)).thenReturn(Optional.of(ip));
    service.releaseFloatingIp(tenant.getId(), id);

    FloatingIpChangedEvent allocated = (FloatingIpChangedEvent) published.get(0);
    FloatingIpChangedEvent released = (FloatingIpChangedEvent) published.get(1);
    assertEquals(id, allocated.floatingIpId());
    assertEquals(tenant.getId(), allocated.tenantId());
    assertEquals(datacenter.getId(), allocated.datacenterId());
    assertEquals(ip.getIpAddress(), allocated.ipAddress());
    assertTrue(allocated.allocated());
    assertFalse(released.allocated());
    assertEquals(id, released.floatingIpId());
  }
}
