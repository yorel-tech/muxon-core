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

import com.yorel.muxon.api.VmAdoptionApi;
import com.yorel.muxon.api.model.AdoptedVm;
import com.yorel.muxon.api.model.AdoptedVmList;
import com.yorel.muxon.api.model.UnmanagedVmList;
import com.yorel.muxon.api.model.VmAdoptRequest;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.VmAdoptionService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class VmAdoptionController implements VmAdoptionApi {

  private final VmAdoptionService adoptionService;

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<UnmanagedVmList> listUnmanagedVms(UUID datacenterId) {
    return ResponseEntity.ok(
        new UnmanagedVmList().items(adoptionService.listUnmanaged(datacenterId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<AdoptedVmList> listAdoptedVms(UUID datacenterId) {
    return ResponseEntity.ok(new AdoptedVmList().items(adoptionService.listAdopted(datacenterId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<AdoptedVm> adoptVm(UUID datacenterId, VmAdoptRequest request) {
    return ResponseEntity.status(201).body(adoptionService.adopt(datacenterId, request));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<Void> releaseAdoptedVm(UUID datacenterId, UUID vmId) {
    adoptionService.release(datacenterId, vmId);
    return ResponseEntity.noContent().build();
  }
}
