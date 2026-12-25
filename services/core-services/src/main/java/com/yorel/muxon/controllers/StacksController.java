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

import com.yorel.muxon.api.model.Stack;
import com.yorel.muxon.api.model.StackList;
import com.yorel.muxon.api.model.VmListResponse;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.services.StackService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.leases.Lease;
import com.yorel.muxon.services.leases.LeaseModels;
import com.yorel.muxon.services.leases.LeaseService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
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
@RequestMapping("/api/v1/tenants/{tenantId}/datacenters/{datacenterId}/stacks")
public class StacksController {

  @Autowired private StackService stackService;
  @Autowired private LeaseService leaseService;

  @Autowired private VmsService vmsService;

  @GetMapping
  @RequiresPermission(Permission.Actions.STACK_READ)
  public ResponseEntity<StackList> listStacks(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int perPage) {
    List<StackEntity> stacks = stackService.listByGrant(tenantId, datacenterId);
    StackList list = new StackList();
    list.setTotal(stacks.size());
    list.setPage(page);
    list.setPerPage(perPage);
    list.setItems(withLeases(stacks.stream().skip((page - 1L) * perPage).limit(perPage).toList()));
    return ResponseEntity.ok(list);
  }

  @PostMapping
  @RequiresPermission(Permission.Actions.STACK_MANAGE)
  public ResponseEntity<Stack> createStack(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    String description = (String) body.get("description");
    @SuppressWarnings("unchecked")
    Map<String, String> metadata = (Map<String, String>) body.get("metadata");
    StackEntity stack =
        stackService.create(
            tenantId, datacenterId, name, description, metadata, time(body.get("expiresAt")));
    return ResponseEntity.status(201).body(withLease(stack));
  }

  @GetMapping("/{stackId}")
  @RequiresPermission(Permission.Actions.STACK_READ)
  public ResponseEntity<Stack> getStack(
      @PathVariable UUID tenantId, @PathVariable UUID datacenterId, @PathVariable UUID stackId) {
    return ResponseEntity.ok(withLease(stackService.getByIdAndTenant(stackId, tenantId)));
  }

  @PutMapping("/{stackId}")
  @RequiresPermission(Permission.Actions.STACK_EDIT)
  public ResponseEntity<Stack> updateStack(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @PathVariable UUID stackId,
      @RequestBody Map<String, Object> body) {
    String name = (String) body.get("name");
    String description = (String) body.get("description");
    @SuppressWarnings("unchecked")
    Map<String, String> metadata = (Map<String, String>) body.get("metadata");
    return ResponseEntity.ok(withLease(stackService.update(stackId, name, description, metadata)));
  }

  @DeleteMapping("/{stackId}")
  @RequiresPermission(Permission.Actions.STACK_MANAGE)
  public ResponseEntity<Void> deleteStack(
      @PathVariable UUID tenantId, @PathVariable UUID datacenterId, @PathVariable UUID stackId) {
    stackService.delete(stackId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/{stackId}/vms")
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<VmListResponse> listStackVms(
      @PathVariable UUID tenantId,
      @PathVariable UUID datacenterId,
      @PathVariable UUID stackId,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int perPage) {
    stackService.getByIdAndTenant(stackId, tenantId);
    return ResponseEntity.ok(vmsService.listStackVms(stackId, page, perPage));
  }

  private Stack withLease(StackEntity stack) {
    return withLeases(List.of(stack)).getFirst();
  }

  private List<Stack> withLeases(List<StackEntity> stacks) {
    Map<UUID, Lease> leases =
        leaseService.ofStacks(stacks.stream().map(StackEntity::getId).toList());
    return stacks.stream()
        .map(
            stack -> {
              Stack model = StackResourceModels.toModel(stack);
              Lease lease = leases.get(stack.getId());
              if (lease != null) {
                model.setLease(LeaseModels.toModel(leaseService.view(lease)));
              }
              return model;
            })
        .toList();
  }

  private static Instant time(Object value) {
    if (value == null) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value.toString()).toInstant();
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("expiresAt must be a date and time with a UTC offset", e);
    }
  }
}
