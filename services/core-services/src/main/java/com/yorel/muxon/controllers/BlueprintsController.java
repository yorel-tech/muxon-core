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

import com.yorel.muxon.api.BlueprintsApi;
import com.yorel.muxon.api.model.Blueprint;
import com.yorel.muxon.api.model.BlueprintDeployRequest;
import com.yorel.muxon.api.model.BlueprintDeployment;
import com.yorel.muxon.api.model.BlueprintWrite;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.blueprint.BlueprintDeployService;
import com.yorel.muxon.services.blueprint.BlueprintService;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BlueprintsController implements BlueprintsApi {

  private final BlueprintService blueprintService;
  private final BlueprintDeployService deployService;

  public BlueprintsController(
      BlueprintService blueprintService, BlueprintDeployService deployService) {
    this.blueprintService = blueprintService;
    this.deployService = deployService;
  }

  @Override
  @RequiresPermission(Permission.Actions.BLUEPRINT_READ)
  public ResponseEntity<List<Blueprint>> listBlueprints(UUID tenantId) {
    return ResponseEntity.ok(blueprintService.list(tenantId));
  }

  @Override
  @RequiresPermission(Permission.Actions.BLUEPRINT_READ)
  public ResponseEntity<Blueprint> getBlueprint(UUID tenantId, UUID blueprintId) {
    return ResponseEntity.ok(blueprintService.get(tenantId, blueprintId));
  }

  @Override
  @RequiresPermission(Permission.Actions.BLUEPRINT_MANAGE)
  public ResponseEntity<Blueprint> createBlueprint(UUID tenantId, BlueprintWrite request) {
    return ResponseEntity.status(201).body(blueprintService.create(tenantId, request));
  }

  @Override
  @RequiresPermission(Permission.Actions.BLUEPRINT_MANAGE)
  public ResponseEntity<Blueprint> updateBlueprint(
      UUID tenantId, UUID blueprintId, BlueprintWrite request) {
    return ResponseEntity.ok(blueprintService.update(tenantId, blueprintId, request));
  }

  @Override
  @RequiresPermission(Permission.Actions.BLUEPRINT_MANAGE)
  public ResponseEntity<Void> deleteBlueprint(UUID tenantId, UUID blueprintId) {
    blueprintService.delete(tenantId, blueprintId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.STACK_MANAGE)
  public ResponseEntity<BlueprintDeployment> deployBlueprint(
      UUID tenantId, UUID blueprintId, BlueprintDeployRequest request) {
    return ResponseEntity.status(202).body(deployService.deploy(tenantId, blueprintId, request));
  }
}
