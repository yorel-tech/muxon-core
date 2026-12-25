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

import com.yorel.muxon.api.model.FloatingIp;
import com.yorel.muxon.api.model.InternetGateway;
import com.yorel.muxon.api.model.NatGateway;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.GatewaysService;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
public class GatewaysController {

  @Autowired private GatewaysService gatewaysService;

  // ─── Internet Gateways ─────────────────────────────────────────────────────

  @GetMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/internet-gateway")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<InternetGateway> getInternetGateway(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    return gatewaysService
        .getInternetGateway(tenantId, vpcId)
        .map(EdgeResourceModels::toModel)
        .map(ResponseEntity::ok)
        .orElse(ResponseEntity.notFound().build());
  }

  @PostMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/internet-gateway")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<InternetGateway> createInternetGateway(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(
                gatewaysService.createInternetGateway(tenantId, vpcId, name)));
  }

  @DeleteMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/internet-gateway")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteInternetGateway(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    gatewaysService.deleteInternetGateway(tenantId, vpcId);
    return ResponseEntity.noContent().build();
  }

  // ─── NAT Gateways ──────────────────────────────────────────────────────────

  @GetMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/nat-gateways")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<NatGateway>> listNatGateways(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    return ResponseEntity.ok(
        gatewaysService.listNatGateways(tenantId, vpcId).stream()
            .map(EdgeResourceModels::toModel)
            .toList());
  }

  @PostMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/nat-gateways")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<NatGateway> createNatGateway(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    UUID subnetId = UUID.fromString((String) body.get("subnetId"));
    UUID floatingIpId = UUID.fromString((String) body.get("floatingIpId"));
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(
                gatewaysService.createNatGateway(tenantId, vpcId, name, subnetId, floatingIpId)));
  }

  @GetMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/nat-gateways/{natGatewayId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<NatGateway> getNatGateway(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID natGatewayId) {
    return ResponseEntity.ok(
        EdgeResourceModels.toModel(gatewaysService.getNatGateway(tenantId, vpcId, natGatewayId)));
  }

  @DeleteMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/nat-gateways/{natGatewayId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteNatGateway(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID natGatewayId) {
    gatewaysService.deleteNatGateway(tenantId, vpcId, natGatewayId);
    return ResponseEntity.noContent().build();
  }

  // ─── Floating IPs ──────────────────────────────────────────────────────────

  @GetMapping("/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<FloatingIp>> listFloatingIps(
      @PathVariable UUID tenantId, @PathVariable UUID datacenterId) {
    return ResponseEntity.ok(
        gatewaysService.listFloatingIps(tenantId, datacenterId).stream()
            .map(EdgeResourceModels::toModel)
            .toList());
  }

  @PostMapping("/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<FloatingIp> allocateFloatingIp(
      @PathVariable UUID tenantId, @PathVariable UUID datacenterId) {
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(gatewaysService.allocateFloatingIp(tenantId, datacenterId)));
  }

  @GetMapping("/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips/{floatingIpId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<FloatingIp> getFloatingIp(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @PathVariable UUID floatingIpId) {
    return ResponseEntity.ok(
        EdgeResourceModels.toModel(gatewaysService.getFloatingIp(tenantId, floatingIpId)));
  }

  @DeleteMapping(
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips/{floatingIpId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> releaseFloatingIp(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @PathVariable UUID floatingIpId) {
    gatewaysService.releaseFloatingIp(tenantId, floatingIpId);
    return ResponseEntity.noContent().build();
  }

  @PostMapping(
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips/{floatingIpId}/associate")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<FloatingIp> associateFloatingIp(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @PathVariable UUID floatingIpId,
      @RequestBody Map<String, Object> body) {
    UUID vmId = UUID.fromString((String) body.get("vmId"));
    String privateIp = (String) body.get("privateIp");
    return ResponseEntity.ok(
        EdgeResourceModels.toModel(
            gatewaysService.associateFloatingIp(tenantId, floatingIpId, vmId, privateIp)));
  }

  @PostMapping(
      "/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/floating-ips/{floatingIpId}/disassociate")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<FloatingIp> disassociateFloatingIp(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @PathVariable UUID floatingIpId) {
    return ResponseEntity.ok(
        EdgeResourceModels.toModel(gatewaysService.disassociateFloatingIp(tenantId, floatingIpId)));
  }
}
