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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.SubnetRbacEntity.SubnetPrincipalType;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.IpamPrefixDelegationRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.SubnetRbacRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Deleting removes the row, and only when nothing uses it any more. */
@ExtendWith(MockitoExtension.class)
class VpcAndStackDeletionTest {

  @Mock private VpcRepository vpcs;
  @Mock private SubnetRepository subnets;
  @Mock private VpnTunnelRepository vpnTunnels;
  @Mock private StackRepository stacks;
  @Mock private IpamPrefixDelegationRepository delegations;
  @Mock private SubnetRbacRepository subnetAccess;
  @InjectMocks private VpcService vpcService;
  @InjectMocks private StackService stackService;

  private final UUID id = UUID.randomUUID();

  @Test
  void removesAVpcWithoutSubnets() {
    VpcEntity vpc = new VpcEntity();
    when(vpcs.findById(id)).thenReturn(Optional.of(vpc));
    vpcService.delete(id);
    verify(vpcs).delete(vpc);
  }

  @Test
  void keepsAVpcWithSubnets() {
    when(vpcs.findById(id)).thenReturn(Optional.of(new VpcEntity()));
    when(subnets.countByVpcId(id)).thenReturn(2L);
    assertThrows(IllegalStateException.class, () -> vpcService.delete(id));
    verify(vpcs, never()).delete(any());
  }

  @Test
  void removesWhatRefersToAStackBeforeTheStack() {
    StackEntity stack = new StackEntity();
    when(stacks.findById(id)).thenReturn(Optional.of(stack));
    stackService.delete(id);
    InOrder order = inOrder(delegations, subnetAccess, stacks);
    order.verify(delegations).deleteAllByStackId(id);
    order.verify(subnetAccess).deleteAllByPrincipal(SubnetPrincipalType.STACK, id);
    order.verify(stacks).delete(stack);
  }

  @Test
  void keepsAStackWithVms() {
    when(stacks.findById(id)).thenReturn(Optional.of(new StackEntity()));
    when(stacks.hasActiveVms(id)).thenReturn(true);
    assertThrows(IllegalStateException.class, () -> stackService.delete(id));
    verify(stacks, never()).delete(any());
    verify(delegations, never()).deleteAllByStackId(any());
  }
}
