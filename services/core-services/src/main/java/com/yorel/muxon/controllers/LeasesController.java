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

import com.yorel.muxon.api.LeasesApi;
import com.yorel.muxon.api.model.LeaseInfo;
import com.yorel.muxon.api.model.LeaseRequest;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.leases.LeaseModels;
import com.yorel.muxon.services.leases.LeaseService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * Expiry dates of VMs and stacks. Changing one needs the permission to stop the VM or manage the
 * stack, because it decides when they stop.
 */
@RestController
public class LeasesController implements LeasesApi {

  private final LeaseService leases;

  public LeasesController(LeaseService leases) {
    this.leases = leases;
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<LeaseInfo> setVmLease(UUID tenantId, UUID vmId, LeaseRequest request) {
    return ResponseEntity.ok(
        LeaseModels.toModel(
            leases.view(
                leases
                    .changeVm(
                        tenantId,
                        vmId,
                        request.getExpiresAt().toInstant(),
                        request.getApprovalNote())
                    .orElseThrow())));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<Void> removeVmLease(UUID tenantId, UUID vmId) {
    leases.changeVm(tenantId, vmId, null);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.STACK_MANAGE)
  public ResponseEntity<LeaseInfo> setStackLease(
      UUID tenantId, UUID datacenterId, UUID stackId, LeaseRequest request) {
    return ResponseEntity.ok(
        LeaseModels.toModel(
            leases.view(
                leases
                    .changeStack(
                        tenantId,
                        datacenterId,
                        stackId,
                        request.getExpiresAt().toInstant(),
                        request.getApprovalNote())
                    .orElseThrow())));
  }

  @Override
  @RequiresPermission(Permission.Actions.STACK_MANAGE)
  public ResponseEntity<Void> removeStackLease(UUID tenantId, UUID datacenterId, UUID stackId) {
    leases.changeStack(tenantId, datacenterId, stackId, null);
    return ResponseEntity.noContent().build();
  }
}
