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
package com.yorel.muxon.controllers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yorel.muxon.db.model.SecurityGroupEntity;
import com.yorel.muxon.db.model.SecurityGroupRuleEntity;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VpcEntity;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StackResourceModelsTest {

  @Test
  void stackNamesItsGrantById() {
    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(UUID.randomUUID());
    StackEntity stack = new StackEntity();
    stack.setId(UUID.randomUUID());
    stack.setName("app");
    stack.setMetadata(Map.of("team", "a"));
    stack.setTenantDatacenterGrant(grant);
    stack.setBlueprintId(UUID.randomUUID());

    var model = StackResourceModels.toModel(stack);

    assertEquals(grant.getId(), model.getTenantDatacenterGrantId());
    assertEquals(stack.getBlueprintId(), model.getBlueprintId());
    assertEquals("app", model.getName());
    assertEquals("a", model.getMetadata().get("team"));
    assertEquals("ACTIVE", model.getStatus().getValue());
    assertNull(model.getCreatedAt());
  }

  @Test
  void securityGroupAndRuleNameTheirParentsById() {
    VpcEntity vpc = new VpcEntity();
    vpc.setId(UUID.randomUUID());
    SecurityGroupEntity group = new SecurityGroupEntity();
    group.setId(UUID.randomUUID());
    group.setName("web");
    group.setVpc(vpc);
    SecurityGroupEntity source = new SecurityGroupEntity();
    source.setId(UUID.randomUUID());
    SecurityGroupRuleEntity rule = new SecurityGroupRuleEntity();
    rule.setSecurityGroup(group);
    rule.setDirection(SecurityGroupRuleEntity.SgDirection.INGRESS);
    rule.setProtocol(SecurityGroupRuleEntity.SgProtocol.TCP);
    rule.setPortRangeMin(443);

    assertEquals(vpc.getId(), StackResourceModels.toModel(group).getVpcId());
    var withoutSource = StackResourceModels.toModel(rule);
    assertEquals(group.getId(), withoutSource.getSecurityGroupId());
    assertEquals(443, withoutSource.getPortRangeMin());
    assertNull(withoutSource.getPortRangeMax());
    assertNull(withoutSource.getSourceSecurityGroupId());

    rule.setSourceSecurityGroup(source);
    assertEquals(source.getId(), StackResourceModels.toModel(rule).getSourceSecurityGroupId());
  }
}
