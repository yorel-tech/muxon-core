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

import com.yorel.muxon.api.PlacementGroupsApi;
import com.yorel.muxon.api.model.PlacementGroup;
import com.yorel.muxon.api.model.PlacementGroupRequest;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.placement.PlacementGroupService;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * The placement groups of a tenant's VMs.
 *
 * <p>An older Enterprise build has this controller and its service itself. The conditions on both
 * can go when no such build is left.
 */
@RestController
@ConditionalOnMissingClass("com.yorel.muxon.ent.controllers.PlacementGroupsController")
public class PlacementGroupsController implements PlacementGroupsApi {

  private final PlacementGroupService service;

  public PlacementGroupsController(PlacementGroupService service) {
    this.service = service;
  }

  @Override
  @RequiresPermission(Permission.Actions.PLACEMENT_GROUP_READ)
  public ResponseEntity<List<PlacementGroup>> listPlacementGroups(
      UUID tenantId, UUID datacenterId) {
    return ResponseEntity.ok(service.list(tenantId, datacenterId));
  }

  @Override
  @RequiresPermission(Permission.Actions.PLACEMENT_GROUP_MANAGE)
  public ResponseEntity<PlacementGroup> createPlacementGroup(
      UUID tenantId, UUID datacenterId, PlacementGroupRequest placementGroupRequest) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(service.create(tenantId, datacenterId, placementGroupRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.PLACEMENT_GROUP_READ)
  public ResponseEntity<PlacementGroup> getPlacementGroup(
      UUID tenantId, UUID datacenterId, UUID groupId) {
    return ResponseEntity.ok(service.get(tenantId, datacenterId, groupId));
  }

  @Override
  @RequiresPermission(Permission.Actions.PLACEMENT_GROUP_MANAGE)
  public ResponseEntity<PlacementGroup> updatePlacementGroup(
      UUID tenantId, UUID datacenterId, UUID groupId, PlacementGroupRequest placementGroupRequest) {
    return ResponseEntity.ok(
        service.update(tenantId, datacenterId, groupId, placementGroupRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.PLACEMENT_GROUP_MANAGE)
  public ResponseEntity<Void> deletePlacementGroup(UUID tenantId, UUID datacenterId, UUID groupId) {
    service.delete(tenantId, datacenterId, groupId);
    return ResponseEntity.noContent().build();
  }

  /** Also needs placement_group:read. */
  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<PlacementGroup> joinPlacementGroup(
      UUID tenantId, UUID datacenterId, UUID groupId, UUID vmId) {
    return ResponseEntity.ok(service.join(tenantId, datacenterId, groupId, vmId));
  }

  /** Also needs placement_group:read. */
  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<PlacementGroup> leavePlacementGroup(
      UUID tenantId, UUID datacenterId, UUID groupId, UUID vmId) {
    return ResponseEntity.ok(service.leave(tenantId, datacenterId, groupId, vmId));
  }
}
