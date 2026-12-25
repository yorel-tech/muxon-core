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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.IpamPrefixDelegationEntity;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.IpamPrefixDelegationRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import jakarta.persistence.EntityNotFoundException;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IpamPrefixDelegationServiceTest {

  private static final UUID SUBNET = UUID.randomUUID();
  private static final UUID STACK = UUID.randomUUID();
  private static final UUID NODE = UUID.randomUUID();

  @Mock private IpamPrefixDelegationRepository delegationRepository;
  @Mock private SubnetRepository subnetRepository;
  @Mock private StackRepository stackRepository;
  @Mock private VmRepository vmRepository;
  @Mock private RouteTablesService routeTablesService;
  @InjectMocks private IpamPrefixDelegationService service;

  private final TenantEntity tenant = tenant();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
  private final StackEntity stack = new StackEntity();

  @BeforeEach
  void setUp() {
    VpcEntity vpc = new VpcEntity();
    vpc.setTenant(tenant);
    SubnetEntity subnet = new SubnetEntity();
    subnet.setVpc(vpc);
    subnet.setCidr("10.20.1.0/24");
    grant.setTenant(tenant);
    stack.setTenantDatacenterGrant(grant);
    when(subnetRepository.findById(SUBNET)).thenReturn(Optional.of(subnet));
    when(stackRepository.findById(STACK)).thenReturn(Optional.of(stack));
    when(vmRepository.findByIdAndTenantId(NODE, tenant.getId()))
        .thenReturn(Optional.of(new VmEntity()));
    when(delegationRepository.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void aPrefixIsDelegatedToAStackAndVmOfTheTenant() {
    IpamPrefixDelegationEntity delegation = service.create(SUBNET, STACK, NODE, "10.20.1.64/28");

    assertSame(stack, delegation.getStack());
    assertEquals(NODE, delegation.getNodeVmId());
  }

  @Test
  void aStackOfAnotherTenantIsNotFound() {
    grant.setTenant(tenant());
    assertNotFound();
  }

  @Test
  void aVmOfAnotherTenantIsNotFound() {
    when(vmRepository.findByIdAndTenantId(NODE, tenant.getId())).thenReturn(Optional.empty());
    assertNotFound();
  }

  private void assertNotFound() {
    assertThrows(
        EntityNotFoundException.class, () -> service.create(SUBNET, STACK, NODE, "10.20.1.64/28"));
    verify(delegationRepository, never()).save(any());
  }

  private static TenantEntity tenant() {
    TenantEntity tenant = new TenantEntity();
    tenant.setId(UUID.randomUUID());
    return tenant;
  }
}
