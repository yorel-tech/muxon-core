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

import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.providers.proxmox.ProxmoxReadinessReport;
import com.yorel.muxon.services.ProxmoxFabricReadinessService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin Proxmox fabric-readiness diagnostics.
 *
 * <p>Exposes the live readiness evaluation (per-node bridge/SDN/MTU/firewall findings plus
 * non-production topology warnings) for one fabric network. The response carries node names,
 * privilege names, and redacted diagnostics only — credentials never leave the provider record.
 * Restricted to system administrators.
 */
@RestController
@RequestMapping("/api/v1/datacenters/{datacenterId}/fabric-networks/{fabricNetworkId}")
@RequiredArgsConstructor
public class ProxmoxFabricReadinessController {

  private final ProxmoxFabricReadinessService readinessService;

  /** Evaluate Proxmox fabric readiness without mutating provider state. */
  @GetMapping("/proxmox-readiness")
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<ProxmoxReadinessReport> getProxmoxReadiness(
      @PathVariable UUID datacenterId, @PathVariable UUID fabricNetworkId) {
    return ResponseEntity.ok(readinessService.checkReadiness(datacenterId, fabricNetworkId));
  }
}
