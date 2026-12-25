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

import com.yorel.muxon.api.model.SecurityGroup;
import com.yorel.muxon.api.model.SecurityGroupRule;
import com.yorel.muxon.api.model.SgDirection;
import com.yorel.muxon.api.model.SgProtocol;
import com.yorel.muxon.api.model.Stack;
import com.yorel.muxon.api.model.StackStatus;
import com.yorel.muxon.db.model.SecurityGroupEntity;
import com.yorel.muxon.db.model.SecurityGroupRuleEntity;
import com.yorel.muxon.db.model.StackEntity;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * API models of stacks, security groups and their rules.
 *
 * <p>The entities must not be returned themselves: they reference each other through lazy
 * relations, so serializing one walks the database or fails.
 */
final class StackResourceModels {

  private StackResourceModels() {}

  static Stack toModel(StackEntity entity) {
    Stack model = new Stack();
    model.setId(entity.getId());
    model.setName(entity.getName());
    model.setDescription(entity.getDescription());
    model.setMetadata(entity.getMetadata());
    model.setTenantDatacenterGrantId(entity.getTenantDatacenterGrant().getId());
    model.setStatus(StackStatus.fromValue(entity.getStatus().name()));
    model.setBlueprintId(entity.getBlueprintId());
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static SecurityGroup toModel(SecurityGroupEntity entity) {
    SecurityGroup model = new SecurityGroup();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setName(entity.getName());
    model.setDescription(entity.getDescription());
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static SecurityGroupRule toModel(SecurityGroupRuleEntity entity) {
    SecurityGroupRule model = new SecurityGroupRule();
    model.setId(entity.getId());
    model.setSecurityGroupId(entity.getSecurityGroup().getId());
    model.setDirection(SgDirection.fromValue(entity.getDirection().name()));
    model.setProtocol(SgProtocol.fromValue(entity.getProtocol().name()));
    model.setPortRangeMin(entity.getPortRangeMin());
    model.setPortRangeMax(entity.getPortRangeMax());
    model.setCidr(entity.getCidr());
    if (entity.getSourceSecurityGroup() != null) {
      model.setSourceSecurityGroupId(entity.getSourceSecurityGroup().getId());
    }
    model.setCreatedAt(time(entity.getCreatedAt()));
    return model;
  }

  private static OffsetDateTime time(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
