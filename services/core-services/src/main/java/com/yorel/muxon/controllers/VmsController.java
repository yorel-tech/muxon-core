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

import com.yorel.muxon.api.VmManagementApi;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmConsoleResponse;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCreateResponse;
import com.yorel.muxon.api.model.VmDeviceAddRequest;
import com.yorel.muxon.api.model.VmDiskAddRequest;
import com.yorel.muxon.api.model.VmIsoAttachRequest;
import com.yorel.muxon.api.model.VmIsoDetachRequest;
import com.yorel.muxon.api.model.VmListResponse;
import com.yorel.muxon.api.model.VmNicAddRequest;
import com.yorel.muxon.api.model.VmOperationResponse;
import com.yorel.muxon.api.model.VmPublishTemplateRequest;
import com.yorel.muxon.api.model.VmPublishTemplateResponse;
import com.yorel.muxon.api.model.VmResizeRequest;
import com.yorel.muxon.api.model.VmSnapshotCreateRequest;
import com.yorel.muxon.api.model.VmSnapshotListResponse;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.api.model.VmUpdateRequest;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.VmDayTwoService;
import com.yorel.muxon.services.VmHardwareService;
import com.yorel.muxon.services.VmsService;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class VmsController implements VmManagementApi {

  @Autowired private VmsService vmsService;

  @Autowired private VmHardwareService vmHardwareService;
  @Autowired private VmDayTwoService dayTwo;

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmCreateResponse> createVm(UUID tenantId, VmCreateRequest request) {
    VmCreateResponse response = vmsService.createVm(tenantId, request);
    // Add Deprecation header when networkName is used without subnetId (task 10.6)
    boolean usesLegacyNetworkName = isLegacyNetworkNameUsed(request);
    if (usesLegacyNetworkName) {
      return ResponseEntity.status(202)
          .header("Deprecation", "true")
          .header("Warning", "299 - \"networkName is deprecated; use subnetId on NIC objects\"")
          .body(response);
    }
    return ResponseEntity.status(202).body(response);
  }

  private boolean isLegacyNetworkNameUsed(VmCreateRequest request) {
    try {
      if (request.getSpec() == null || request.getSpec().getNetwork() == null) return false;
      var nics = request.getSpec().getNetwork().getNics();
      if (nics == null || nics.isEmpty()) return false;
      return nics.stream()
          .anyMatch(
              nic -> {
                try {
                  return nic.getSubnetId() == null && nic.getNetworkName() != null;
                } catch (Exception e) {
                  return false;
                }
              });
    } catch (Exception e) {
      return false;
    }
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<VmListResponse> listVms(
      UUID tenantId,
      Integer page,
      Integer perPage,
      VmStatus status,
      UUID tenantDatacenterGrantId,
      String tags,
      String sort,
      String order) {
    VmListResponse result =
        vmsService.listVms(
            tenantId, page, perPage, status, tenantDatacenterGrantId, tags, sort, order);
    return ResponseEntity.ok(result);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<Vm> getVm(UUID tenantId, UUID vmId) {
    Vm vm = vmsService.getVm(tenantId, vmId);
    return ResponseEntity.ok(vm);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_EDIT)
  public ResponseEntity<Vm> patchVm(UUID tenantId, UUID vmId, VmUpdateRequest request) {
    Vm vm = vmsService.patchVm(tenantId, vmId, request);
    return ResponseEntity.ok(vm);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> deleteVm(UUID tenantId, UUID vmId) {
    VmOperationResponse response = vmsService.deleteVm(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> startVm(UUID tenantId, UUID vmId) {
    VmOperationResponse response = vmsService.startVm(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> stopVm(UUID tenantId, UUID vmId) {
    VmOperationResponse response = vmsService.stopVm(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> restartVm(UUID tenantId, UUID vmId) {
    VmOperationResponse response = vmsService.restartVm(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> suspendVm(UUID tenantId, UUID vmId) {
    VmOperationResponse response = vmsService.suspendVm(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> resumeVm(UUID tenantId, UUID vmId) {
    VmOperationResponse response = vmsService.resumeVm(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_CONSOLE)
  public ResponseEntity<VmConsoleResponse> getVmConsole(UUID tenantId, UUID vmId) {
    VmConsoleResponse response = vmsService.getVmConsole(tenantId, vmId);
    return ResponseEntity.ok(response);
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> attachVmIso(
      UUID tenantId, UUID vmId, VmIsoAttachRequest vmIsoAttachRequest) {
    return ResponseEntity.accepted()
        .body(vmsService.attachVmIso(tenantId, vmId, vmIsoAttachRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> detachVmIso(
      UUID tenantId, UUID vmId, VmIsoDetachRequest vmIsoDetachRequest) {
    return ResponseEntity.accepted()
        .body(vmsService.detachVmIso(tenantId, vmId, vmIsoDetachRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_PUBLISH_TEMPLATE)
  public ResponseEntity<VmPublishTemplateResponse> publishVmAsTemplate(
      UUID tenantId, UUID vmId, VmPublishTemplateRequest vmPublishTemplateRequest) {
    return ResponseEntity.accepted()
        .body(vmsService.publishVmAsTemplate(tenantId, vmId, vmPublishTemplateRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> addVmDisk(
      UUID tenantId, UUID vmId, VmDiskAddRequest vmDiskAddRequest) {
    return ResponseEntity.accepted()
        .body(vmHardwareService.addDisk(tenantId, vmId, vmDiskAddRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> removeVmDisk(UUID tenantId, UUID vmId, Integer slot) {
    return ResponseEntity.accepted().body(vmHardwareService.removeDisk(tenantId, vmId, slot));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> addVmNic(
      UUID tenantId, UUID vmId, VmNicAddRequest vmNicAddRequest) {
    return ResponseEntity.accepted()
        .body(vmHardwareService.addNic(tenantId, vmId, vmNicAddRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> removeVmNic(UUID tenantId, UUID vmId, Integer slot) {
    return ResponseEntity.accepted().body(vmHardwareService.removeNic(tenantId, vmId, slot));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> addVmDevice(
      UUID tenantId, UUID vmId, VmDeviceAddRequest vmDeviceAddRequest) {
    return ResponseEntity.accepted()
        .body(vmHardwareService.addDevice(tenantId, vmId, vmDeviceAddRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> removeVmDevice(
      UUID tenantId, UUID vmId, Integer slot) {
    return ResponseEntity.accepted().body(vmHardwareService.removeDevice(tenantId, vmId, slot));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> resizeVm(
      UUID tenantId, UUID vmId, VmResizeRequest vmResizeRequest) {
    return ResponseEntity.accepted().body(dayTwo.resize(tenantId, vmId, vmResizeRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<VmSnapshotListResponse> listVmSnapshots(UUID tenantId, UUID vmId) {
    return ResponseEntity.ok(dayTwo.listSnapshots(tenantId, vmId));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> createVmSnapshot(
      UUID tenantId, UUID vmId, VmSnapshotCreateRequest vmSnapshotCreateRequest) {
    return ResponseEntity.accepted()
        .body(dayTwo.createSnapshot(tenantId, vmId, vmSnapshotCreateRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> deleteVmSnapshot(
      UUID tenantId, UUID vmId, UUID snapshotId) {
    return ResponseEntity.accepted().body(dayTwo.deleteSnapshot(tenantId, vmId, snapshotId));
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<VmOperationResponse> revertVmSnapshot(
      UUID tenantId, UUID vmId, UUID snapshotId) {
    return ResponseEntity.accepted().body(dayTwo.revertSnapshot(tenantId, vmId, snapshotId));
  }
}
