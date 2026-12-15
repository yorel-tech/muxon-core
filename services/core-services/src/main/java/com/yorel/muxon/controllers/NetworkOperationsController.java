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
import com.yorel.muxon.services.NetworkOperationsService;
import com.yorel.muxon.services.NetworkOperationsService.OperationView;
import com.yorel.muxon.services.NetworkReconcileJob;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operator diagnostics for provider network operations. Tenant authorities cannot call it. */
@RestController
@RequestMapping("/api/v1/providers/{providerId}/network-operations")
public class NetworkOperationsController {

  @Autowired private NetworkOperationsService operations;

  @Autowired private NetworkReconcileJob reconcileJob;

  @GetMapping
  @RequiresPermission(Permission.Actions.NETWORK_OPERATION_READ)
  public ResponseEntity<Diagnostics> list(@PathVariable UUID providerId) {
    return ResponseEntity.ok(
        new Diagnostics(providerId, operations.reconciliationStatus(), operations.history()));
  }

  @PostMapping("/reconcile")
  @RequiresPermission(Permission.Actions.NETWORK_OPERATION_RECONCILE)
  public ResponseEntity<ReconcileResult> reconcile(@PathVariable UUID providerId) {
    boolean started = reconcileJob.onDemand(providerId);
    return ResponseEntity.ok(new ReconcileResult(providerId, started));
  }

  public record Diagnostics(
      UUID providerId, String reconciliationStatus, List<OperationView> operations) {}

  public record ReconcileResult(UUID providerId, boolean started) {}
}
