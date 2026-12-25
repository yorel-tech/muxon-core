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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.PublicIpPoolEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.NetworkEdgeNodeRepository;
import com.yorel.muxon.db.repository.PublicIpPoolRepository;
import java.util.ArrayList;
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
class PublicIpPoolsServiceTest {

  @Mock private PublicIpPoolRepository poolRepository;
  @Mock private DatacenterRepository datacenterRepository;
  @Mock private FloatingIpRepository floatingIpRepository;
  @Mock private NetworkEdgeNodeRepository edgeNodeRepository;
  @Mock private DatacenterEntity datacenter;
  @InjectMocks private PublicIpPoolsService service;

  private final PublicIpPoolEntity pool = new PublicIpPoolEntity();
  private final List<FloatingIpEntity> allocated = new ArrayList<>();

  @BeforeEach
  void setUp() {
    pool.setId(UUID.randomUUID());
    pool.setCidr("203.0.113.0/29");
    pool.setTotalIps(6);
    pool.setDatacenter(datacenter);
    when(poolRepository.findForUpdate(pool.getId())).thenReturn(Optional.of(pool));
    when(floatingIpRepository.findByPublicIpPoolId(pool.getId())).thenReturn(allocated);
  }

  @Test
  void everyAddressIsUniqueAndTheRouterIsNeverHandedOut() {
    NetworkEdgeNodeEntity node = new NetworkEdgeNodeEntity();
    node.setCapabilities("{\"upstreamNextHop\":\"203.0.113.1\"}");
    when(edgeNodeRepository.findByDatacenterId(any())).thenReturn(List.of(node));
    when(poolRepository.findById(pool.getId())).thenReturn(Optional.of(pool));

    List<String> taken = new ArrayList<>();
    for (Optional<String> next = take(); next.isPresent(); next = take()) {
      taken.add(next.get());
    }

    assertEquals(
        List.of("203.0.113.2", "203.0.113.3", "203.0.113.4", "203.0.113.5", "203.0.113.6"), taken);
    allocated.remove(1);
    assertEquals(Optional.of("203.0.113.3"), service.takeAddress(pool.getId()));
  }

  private Optional<String> take() {
    Optional<String> address = service.takeAddress(pool.getId());
    address.ifPresent(
        value -> {
          FloatingIpEntity floatingIp = new FloatingIpEntity();
          floatingIp.setIpAddress(value);
          allocated.add(floatingIp);
        });
    return address;
  }
}
