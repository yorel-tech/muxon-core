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
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.RouteTableEntryEntity.RouteTargetType;
import com.yorel.muxon.services.RouteTablesService;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/route-tables")
public class RouteTablesController {

  @Autowired private VpcService vpcService;

  @Autowired private RouteTablesService routeTablesService;

  @GetMapping
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<RouteTable>> listRouteTables(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    vpcService.getByIdAndTenant(vpcId, tenantId);
    return ResponseEntity.ok(
        routeTablesService.listByVpc(vpcId).stream().map(VpcResourceModels::toModel).toList());
  }

  @PostMapping
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<RouteTable> createRouteTable(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    vpcService.getByIdAndTenant(vpcId, tenantId);
    return ResponseEntity.status(201)
        .body(VpcResourceModels.toModel(routeTablesService.create(vpcId, name)));
  }

  @GetMapping("/{routeTableId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<RouteTable> getRouteTable(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID routeTableId) {
    return ResponseEntity.ok(
        VpcResourceModels.toModel(routeTablesService.getInVpc(tenantId, vpcId, routeTableId)));
  }

  @DeleteMapping("/{routeTableId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteRouteTable(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID routeTableId) {
    routeTablesService.getInVpc(tenantId, vpcId, routeTableId);
    routeTablesService.delete(routeTableId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/{routeTableId}/entries")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<RouteTableEntry>> listEntries(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID routeTableId) {
    routeTablesService.getInVpc(tenantId, vpcId, routeTableId);
    return ResponseEntity.ok(
        routeTablesService.listEntries(routeTableId).stream()
            .map(VpcResourceModels::toModel)
            .toList());
  }

  @PostMapping("/{routeTableId}/entries")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<RouteTableEntry> addEntry(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID routeTableId,
      @RequestBody Map<String, Object> body) {
    routeTablesService.getInVpc(tenantId, vpcId, routeTableId);
    String destinationCidr = (String) body.get("destinationCidr");
    RouteTargetType targetType = RouteTargetType.valueOf((String) body.get("targetType"));
    UUID targetId =
        body.get("targetId") != null ? UUID.fromString((String) body.get("targetId")) : null;
    return ResponseEntity.status(201)
        .body(
            VpcResourceModels.toModel(
                routeTablesService.addEntry(routeTableId, destinationCidr, targetType, targetId)));
  }

  @DeleteMapping("/{routeTableId}/entries/{entryId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteEntry(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID routeTableId,
      @PathVariable UUID entryId) {
    routeTablesService.getInVpc(tenantId, vpcId, routeTableId);
    routeTablesService.deleteEntry(routeTableId, entryId);
    return ResponseEntity.noContent().build();
  }
}
