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

import com.yorel.muxon.api.model.VpnTunnel;
import com.yorel.muxon.api.model.VpnTunnelCreate;
import com.yorel.muxon.api.model.VpnTunnelUpdate;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.VpnTunnelsService;
import com.yorel.muxon.services.VpnTunnelsService.Settings;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/vpcs/{vpcId}/vpn-tunnels")
public class VpnTunnelsController {

  private final VpnTunnelsService service;

  public VpnTunnelsController(VpnTunnelsService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<List<VpnTunnel>> listVpnTunnels(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId) {
    return ResponseEntity.ok(
        service.list(tenantId, vpcId).stream().map(EdgeResourceModels::toModel).toList());
  }

  @PostMapping
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<VpnTunnel> createVpnTunnel(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @RequestBody VpnTunnelCreate body) {
    if (body.getFloatingIpId() == null) {
      throw new IllegalArgumentException("floatingIpId is required");
    }
    Settings settings =
        new Settings(
            body.getName(),
            body.getPeerAddress(),
            body.getPeerId(),
            body.getRemoteCidrs(),
            body.getPreSharedKey());
    return ResponseEntity.status(201)
        .body(
            EdgeResourceModels.toModel(
                service.create(tenantId, vpcId, body.getFloatingIpId(), settings)));
  }

  @GetMapping("/{vpnTunnelId}")
  @RequiresPermission(Permission.Actions.VPC_READ)
  public ResponseEntity<VpnTunnel> getVpnTunnel(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID vpnTunnelId) {
    return ResponseEntity.ok(EdgeResourceModels.toModel(service.get(tenantId, vpcId, vpnTunnelId)));
  }

  @PatchMapping("/{vpnTunnelId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<VpnTunnel> updateVpnTunnel(
      @PathVariable UUID tenantId,
      @PathVariable UUID vpcId,
      @PathVariable UUID vpnTunnelId,
      @RequestBody VpnTunnelUpdate body) {
    Settings settings =
        new Settings(
            body.getName(),
            body.getPeerAddress(),
            body.getPeerId(),
            body.getRemoteCidrs(),
            body.getPreSharedKey());
    return ResponseEntity.ok(
        EdgeResourceModels.toModel(service.update(tenantId, vpcId, vpnTunnelId, settings)));
  }

  @DeleteMapping("/{vpnTunnelId}")
  @RequiresPermission(Permission.Actions.NETWORK_EDIT)
  public ResponseEntity<Void> deleteVpnTunnel(
      @PathVariable UUID tenantId, @PathVariable UUID vpcId, @PathVariable UUID vpnTunnelId) {
    service.delete(tenantId, vpcId, vpnTunnelId);
    return ResponseEntity.noContent().build();
  }
}
