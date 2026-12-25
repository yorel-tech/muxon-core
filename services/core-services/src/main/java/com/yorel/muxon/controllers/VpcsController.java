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

import com.yorel.muxon.api.model.Vpc;
import com.yorel.muxon.api.model.VpcList;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.VpcService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/vpcs")
public class VpcsController {

  @Autowired private VpcService vpcService;

  @GetMapping
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<VpcList> listVpcs(
      @PathVariable UUID tenantId,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int perPage) {
    List<Vpc> vpcs =
        vpcService.listByTenant(tenantId).stream().map(VpcResourceModels::toModel).toList();
    VpcList list = new VpcList();
    list.setTotal(vpcs.size());
    list.setPage(page);
    list.setPerPage(perPage);
    list.setItems(vpcs.stream().skip((page - 1L) * perPage).limit(perPage).toList());
    return ResponseEntity.ok(list);
  }

  @PostMapping
  @RequiresPermission(Permission.Actions.VPC_MANAGE)
  public ResponseEntity<Vpc> createVpc(
      @PathVariable UUID tenantId, @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    String cidr = (String) body.get("cidr");
    String description = (String) body.get("description");
    @SuppressWarnings("unchecked")
    Map<String, String> metadata = (Map<String, String>) body.get("metadata");
    return ResponseEntity.status(201)
        .body(
            VpcResourceModels.toModel(
                vpcService.create(tenantId, name, cidr, description, metadata)));
  }

  @GetMapping("/{vpcId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<Vpc> getVpc(@PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    return ResponseEntity.ok(
        VpcResourceModels.toModel(vpcService.getByIdAndTenant(vpcId, tenantId)));
  }

  @PutMapping("/{vpcId}")
  @RequiresPermission(Permission.Actions.VPC_EDIT)
  public ResponseEntity<Vpc> updateVpc(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    String description = (String) body.get("description");
    vpcService.getByIdAndTenant(vpcId, tenantId);
    return ResponseEntity.ok(
        VpcResourceModels.toModel(vpcService.update(vpcId, name, description)));
  }

  @DeleteMapping("/{vpcId}")
  @RequiresPermission(Permission.Actions.VPC_MANAGE)
  public ResponseEntity<Void> deleteVpc(@PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    vpcService.getByIdAndTenant(vpcId, tenantId);
    vpcService.delete(vpcId);
    return ResponseEntity.noContent().build();
  }
}
