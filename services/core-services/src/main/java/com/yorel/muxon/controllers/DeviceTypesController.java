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

import com.yorel.muxon.api.DeviceTypesApi;
import com.yorel.muxon.api.model.DatacenterHardware;
import com.yorel.muxon.api.model.DeviceType;
import com.yorel.muxon.api.model.DeviceTypeRequest;
import com.yorel.muxon.api.model.TenantHardware;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.placement.DeviceTypeService;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * The USB devices and GPUs that datacenters offer.
 *
 * <p>An older Enterprise build has this controller and its service itself. The conditions on both
 * can go when no such build is left.
 */
@RestController
@ConditionalOnMissingClass("com.yorel.muxon.ent.controllers.HardwareTypesController")
public class DeviceTypesController implements DeviceTypesApi {

  private final DeviceTypeService service;

  public DeviceTypesController(DeviceTypeService service) {
    this.service = service;
  }

  @Override
  @RequiresPermission(Permission.Actions.HARDWARE_TYPE_READ)
  public ResponseEntity<DatacenterHardware> getDatacenterHardware(UUID datacenterId) {
    return ResponseEntity.ok(service.hardware(datacenterId));
  }

  @Override
  @RequiresPermission(Permission.Actions.HARDWARE_TYPE_READ)
  public ResponseEntity<List<DeviceType>> listDeviceTypes(UUID datacenterId) {
    return ResponseEntity.ok(service.list(datacenterId));
  }

  @Override
  @RequiresPermission(Permission.Actions.HARDWARE_TYPE_MANAGE)
  public ResponseEntity<DeviceType> createDeviceType(
      UUID datacenterId, DeviceTypeRequest deviceTypeRequest) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(service.create(datacenterId, deviceTypeRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.HARDWARE_TYPE_MANAGE)
  public ResponseEntity<DeviceType> updateDeviceType(
      UUID datacenterId, UUID deviceTypeId, DeviceTypeRequest deviceTypeRequest) {
    return ResponseEntity.ok(service.update(datacenterId, deviceTypeId, deviceTypeRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.HARDWARE_TYPE_MANAGE)
  public ResponseEntity<Void> deleteDeviceType(UUID datacenterId, UUID deviceTypeId) {
    service.delete(datacenterId, deviceTypeId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<TenantHardware> listTenantHardwareTypes(UUID tenantId, UUID datacenterId) {
    return ResponseEntity.ok(service.ofTenant(tenantId, datacenterId));
  }
}
