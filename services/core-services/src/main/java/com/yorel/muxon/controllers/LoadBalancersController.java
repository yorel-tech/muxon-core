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

import com.yorel.muxon.api.model.LoadBalancer;
import com.yorel.muxon.api.model.LoadBalancerListener;
import com.yorel.muxon.api.model.LoadBalancerListenerCreate;
import com.yorel.muxon.api.model.LoadBalancerTarget;
import com.yorel.muxon.api.model.LoadBalancerTargetCreate;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.LoadBalancerEntity.LbScheme;
import com.yorel.muxon.services.LoadBalancersService;
import jakarta.validation.Valid;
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
@RequestMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/load-balancers")
public class LoadBalancersController {

  @Autowired private LoadBalancersService loadBalancersService;

  @GetMapping
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<LoadBalancer>> listLoadBalancers(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    return ResponseEntity.ok(
        loadBalancersService.listByVpc(tenantId, vpcId).stream()
            .map(EdgeResourceModels::toModel)
            .toList());
  }

  @PostMapping
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<LoadBalancer> createLoadBalancer(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    UUID subnetId = UUID.fromString((String) body.get("subnetId"));
    LbScheme scheme = LbScheme.valueOf((String) body.get("scheme"));
    UUID floatingIpId =
        body.get("floatingIpId") != null
            ? UUID.fromString((String) body.get("floatingIpId"))
            : null;
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(
                loadBalancersService.create(
                    tenantId, vpcId, name, subnetId, scheme, floatingIpId)));
  }

  @GetMapping("/{loadBalancerId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<LoadBalancer> getLoadBalancer(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID loadBalancerId) {
    return ResponseEntity.ok(
        EdgeResourceModels.toModel(loadBalancersService.getById(tenantId, vpcId, loadBalancerId)));
  }

  @DeleteMapping("/{loadBalancerId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteLoadBalancer(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID loadBalancerId) {
    loadBalancersService.delete(tenantId, vpcId, loadBalancerId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/{loadBalancerId}/listeners")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<LoadBalancerListener>> listListeners(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID loadBalancerId) {
    return ResponseEntity.ok(
        loadBalancersService.listListeners(tenantId, vpcId, loadBalancerId).stream()
            .map(EdgeResourceModels::toModel)
            .toList());
  }

  @PostMapping("/{loadBalancerId}/listeners")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<LoadBalancerListener> createListener(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID loadBalancerId,
      @Valid @RequestBody LoadBalancerListenerCreate body) {
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(
                loadBalancersService.addListener(
                    tenantId,
                    vpcId,
                    loadBalancerId,
                    body.getProtocol() == null ? null : body.getProtocol().getValue(),
                    body.getPort(),
                    body.getTargetPort())));
  }

  @DeleteMapping("/{loadBalancerId}/listeners/{listenerId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteListener(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID loadBalancerId,
      @PathVariable UUID listenerId) {
    loadBalancersService.deleteListener(tenantId, vpcId, loadBalancerId, listenerId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/{loadBalancerId}/targets")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<LoadBalancerTarget>> listTargets(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID loadBalancerId) {
    return ResponseEntity.ok(
        loadBalancersService.listTargets(tenantId, vpcId, loadBalancerId).stream()
            .map(EdgeResourceModels::toModel)
            .toList());
  }

  @PostMapping("/{loadBalancerId}/targets")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<LoadBalancerTarget> createTarget(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID loadBalancerId,
      @Valid @RequestBody LoadBalancerTargetCreate body) {
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(
                loadBalancersService.addTarget(
                    tenantId,
                    vpcId,
                    loadBalancerId,
                    body.getVmId(),
                    body.getIpAddress(),
                    body.getPort(),
                    body.getWeight() == null ? 1 : body.getWeight())));
  }

  @DeleteMapping("/{loadBalancerId}/targets/{targetId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteTarget(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID loadBalancerId,
      @PathVariable UUID targetId) {
    loadBalancersService.deleteTarget(tenantId, vpcId, loadBalancerId, targetId);
    return ResponseEntity.noContent().build();
  }
}
