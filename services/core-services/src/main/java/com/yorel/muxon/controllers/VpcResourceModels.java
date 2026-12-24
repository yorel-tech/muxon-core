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

import com.yorel.muxon.api.model.RouteTable;
import com.yorel.muxon.api.model.RouteTableEntry;
import com.yorel.muxon.api.model.RouteTargetType;
import com.yorel.muxon.api.model.Subnet;
import com.yorel.muxon.api.model.SubnetRbac;
import com.yorel.muxon.api.model.SubnetStatus;
import com.yorel.muxon.api.model.Vpc;
import com.yorel.muxon.api.model.VpcStatus;
import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetRbacEntity;
import com.yorel.muxon.db.model.VpcEntity;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * API models of VPCs, subnets, and route tables.
 *
 * <p>The entities must not be returned themselves, for the reason given in {@link
 * EdgeResourceModels}.
 */
final class VpcResourceModels {

  private VpcResourceModels() {}

  static Vpc toModel(VpcEntity entity) {
    Vpc model = new Vpc();
    model.setId(entity.getId());
    model.setTenantId(entity.getTenant().getId());
    model.setName(entity.getName());
    model.setCidr(entity.getCidr());
    model.setDescription(entity.getDescription());
    model.setStatus(VpcStatus.fromValue(entity.getStatus().name()));
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static Subnet toModel(SubnetEntity entity) {
    Subnet model = new Subnet();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setDatacenterId(entity.getDatacenter().getId());
    model.setName(entity.getName());
    model.setCidr(entity.getCidr());
    model.setGatewayIp(entity.getGatewayIp());
    model.setDnsServers(entity.getDnsServers());
    model.setPublic(entity.isPublic());
    model.setAvailabilityZone(entity.getAvailabilityZone());
    model.setStatus(SubnetStatus.fromValue(entity.getStatus().name()));
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static SubnetRbac toModel(SubnetRbacEntity entity) {
    SubnetRbac model = new SubnetRbac();
    model.setId(entity.getId());
    model.setSubnetId(entity.getSubnet().getId());
    model.setPrincipalType(
        SubnetRbac.PrincipalTypeEnum.fromValue(entity.getPrincipalType().name()));
    model.setPrincipalId(entity.getPrincipalId());
    model.setPermissions(
        entity.getPermissions().stream().map(SubnetRbac.PermissionsEnum::fromValue).toList());
    model.setCreatedAt(time(entity.getCreatedAt()));
    return model;
  }

  static RouteTable toModel(RouteTableEntity entity) {
    RouteTable model = new RouteTable();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setName(entity.getName());
    model.setIsMain(entity.isMain());
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static RouteTableEntry toModel(RouteTableEntryEntity entity) {
    RouteTableEntry model = new RouteTableEntry();
    model.setId(entity.getId());
    model.setRouteTableId(entity.getRouteTable().getId());
    model.setDestinationCidr(entity.getDestinationCidr());
    model.setTargetType(RouteTargetType.fromValue(entity.getTargetType().name()));
    model.setTargetId(entity.getTargetId());
    model.setCreatedAt(time(entity.getCreatedAt()));
    return model;
  }

  private static OffsetDateTime time(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
