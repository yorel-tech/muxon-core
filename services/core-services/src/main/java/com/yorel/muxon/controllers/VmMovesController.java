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

import com.yorel.muxon.api.VmMovesApi;
import com.yorel.muxon.api.model.VmMoveCreateRequest;
import com.yorel.muxon.api.model.VmMoveInfo;
import com.yorel.muxon.api.model.VmMoveList;
import com.yorel.muxon.api.model.VmMoveReadinessList;
import com.yorel.muxon.api.model.VmMoveTargets;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.moves.VmMoveService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** Moves of VMs between the servers of a datacenter. */
@RestController
public class VmMovesController implements VmMovesApi {

  private final VmMoveService service;

  public VmMovesController(VmMoveService service) {
    this.service = service;
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<VmMoveList> listVmMoves(UUID datacenterId) {
    return ResponseEntity.ok(new VmMoveList().items(service.list(datacenterId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<VmMoveInfo> moveVm(UUID datacenterId, VmMoveCreateRequest request) {
    return ResponseEntity.accepted().body(service.move(datacenterId, request));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<VmMoveInfo> cancelVmMove(UUID datacenterId, UUID moveId) {
    return ResponseEntity.accepted().body(service.cancel(datacenterId, moveId));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<VmMoveTargets> listVmMoveTargets(UUID datacenterId, UUID vmId) {
    return ResponseEntity.ok(service.targets(datacenterId, vmId));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<VmMoveReadinessList> listMovableVms(UUID datacenterId, UUID nodeId) {
    return ResponseEntity.ok(
        new VmMoveReadinessList().items(service.movable(datacenterId, nodeId)));
  }
}
