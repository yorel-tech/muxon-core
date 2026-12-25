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

import com.yorel.muxon.api.model.Subnet;
import com.yorel.muxon.api.model.SubnetList;
import com.yorel.muxon.api.model.SubnetRbac;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetRbacEntity.SubnetPrincipalType;
import com.yorel.muxon.services.SubnetRbacService;
import com.yorel.muxon.services.SubnetService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}")
public class SubnetsController {

  @Autowired private VpcService vpcService;

  @Autowired private SubnetService subnetService;

  @Autowired private SubnetRbacService subnetRbacService;

  @GetMapping("/subnets")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<SubnetList> listSubnets(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestParam(required = false) UUID stack,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int perPage) {
    vpcService.getByIdAndTenant(vpcId, tenantId);
    List<SubnetEntity> subnets =
        stack != null
            ? subnetService.listByVpcForStack(tenantId, vpcId, stack)
            : subnetService.listByVpc(vpcId);
    SubnetList list = new SubnetList();
    list.setTotal(subnets.size());
    list.setPage(page);
    list.setPerPage(perPage);
    list.setItems(
        subnets.stream()
            .skip((page - 1L) * perPage)
            .limit(perPage)
            .map(VpcResourceModels::toModel)
            .toList());
    return ResponseEntity.ok(list);
  }

  @PostMapping("/subnets")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Subnet> createSubnet(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    String cidr = (String) body.get("cidr");
    UUID datacenterId = UUID.fromString((String) body.get("datacenterId"));
    String gatewayIp = (String) body.get("gatewayIp");
    @SuppressWarnings("unchecked")
    List<String> dnsServers = (List<String>) body.get("dnsServers");
    boolean isPublic = Boolean.TRUE.equals(body.get("public"));
    String availabilityZone = (String) body.get("availabilityZone");
    SubnetEntity subnet =
        subnetService.create(
            tenantId,
            vpcId,
            name,
            cidr,
            datacenterId,
            gatewayIp,
            dnsServers,
            isPublic,
            availabilityZone);
    return ResponseEntity.status(201).body(VpcResourceModels.toModel(subnet));
  }

  @GetMapping("/subnets/{subnetId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<Subnet> getSubnet(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID subnetId) {
    return ResponseEntity.ok(
        VpcResourceModels.toModel(subnetService.getInVpc(tenantId, vpcId, subnetId)));
  }

  @DeleteMapping("/subnets/{subnetId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteSubnet(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID subnetId) {
    subnetService.getInVpc(tenantId, vpcId, subnetId);
    subnetService.delete(subnetId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/subnets/{subnetId}/access")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<SubnetRbac>> listSubnetRbac(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID subnetId) {
    subnetService.getInVpc(tenantId, vpcId, subnetId);
    return ResponseEntity.ok(
        subnetRbacService.listBySubnet(subnetId).stream().map(VpcResourceModels::toModel).toList());
  }

  @PostMapping("/subnets/{subnetId}/access")
  @RequiresPermission(Permission.Actions.SUBNET_RBAC_MANAGE)
  public ResponseEntity<SubnetRbac> createSubnetRbac(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID subnetId,
      @RequestBody Map<String, Object> body) {
    subnetService.getInVpc(tenantId, vpcId, subnetId);
    SubnetPrincipalType principalType =
        SubnetPrincipalType.valueOf((String) body.get("principalType"));
    UUID principalId = UUID.fromString((String) body.get("principalId"));
    @SuppressWarnings("unchecked")
    List<String> permissions = (List<String>) body.get("permissions");
    return ResponseEntity.status(201)
        .body(
            VpcResourceModels.toModel(
                subnetRbacService.create(subnetId, principalType, principalId, permissions)));
  }

  @DeleteMapping("/subnets/{subnetId}/access/{rbacId}")
  @RequiresPermission(Permission.Actions.SUBNET_RBAC_MANAGE)
  public ResponseEntity<Void> deleteSubnetRbac(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID subnetId,
      @PathVariable UUID rbacId) {
    subnetService.getInVpc(tenantId, vpcId, subnetId);
    subnetRbacService.delete(subnetId, rbacId);
    return ResponseEntity.noContent().build();
  }
}
