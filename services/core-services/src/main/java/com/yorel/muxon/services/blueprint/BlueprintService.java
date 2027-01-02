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
package com.yorel.muxon.services.blueprint;

import com.yorel.muxon.api.model.Blueprint;
import com.yorel.muxon.api.model.BlueprintWrite;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.BlueprintEntity;
import com.yorel.muxon.db.repository.BlueprintRepository;
import com.yorel.muxon.services.placement.VmPlacement;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Stores a tenant's blueprints. */
@Service
public class BlueprintService {

  private final BlueprintRepository blueprintRepository;

  @Autowired
  public BlueprintService(BlueprintRepository blueprintRepository) {
    this.blueprintRepository = blueprintRepository;
  }

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  /** Until no test of Enterprise passes a mapper any more. */
  @Deprecated(forRemoval = true)
  public BlueprintService(BlueprintRepository blueprintRepository, ObjectMapper unused) {
    this(blueprintRepository);
  }

  @Transactional(readOnly = true)
  public List<Blueprint> list(UUID tenantId) {
    return blueprintRepository.findByTenantIdOrderByName(tenantId).stream()
        .map(this::toApi)
        .toList();
  }

  @Transactional(readOnly = true)
  public Blueprint get(UUID tenantId, UUID blueprintId) {
    return toApi(require(tenantId, blueprintId));
  }

  @Transactional
  public Blueprint create(UUID tenantId, BlueprintWrite request) {
    BlueprintEntity entity = new BlueprintEntity();
    entity.setTenantId(tenantId);
    return save(entity, request);
  }

  @Transactional
  public Blueprint update(UUID tenantId, UUID blueprintId, BlueprintWrite request) {
    return save(require(tenantId, blueprintId), request);
  }

  @Transactional
  public void delete(UUID tenantId, UUID blueprintId) {
    blueprintRepository.delete(require(tenantId, blueprintId));
  }

  BlueprintEntity require(UUID tenantId, UUID blueprintId) {
    return blueprintRepository
        .findByIdAndTenantId(blueprintId, tenantId)
        .orElseThrow(() -> new EntityNotFoundException("Blueprint not found: " + blueprintId));
  }

  private Blueprint save(BlueprintEntity entity, BlueprintWrite request) {
    String name = request.getName().strip();
    if (name.isEmpty()) {
      throw new IllegalArgumentException("name is required");
    }
    if (BlueprintParser.parse(request.getDefinition()).needsEnterprise()) {
      placement.requireEdition("CPU types");
    }
    blueprintRepository
        .findByTenantIdAndName(entity.getTenantId(), name)
        .filter(other -> !other.getId().equals(entity.getId()))
        .ifPresent(
            other -> {
              throw new IllegalStateException("A blueprint named " + name + " already exists");
            });
    entity.setName(name);
    entity.setDescription(request.getDescription());
    entity.setDefinition(request.getDefinition());
    return toApi(blueprintRepository.saveAndFlush(entity));
  }

  private Blueprint toApi(BlueprintEntity entity) {
    return new Blueprint()
        .id(entity.getId())
        .name(entity.getName())
        .description(entity.getDescription())
        .definition(entity.getDefinition())
        .inputs(BlueprintFormat.inputs(entity.getDefinition()))
        .createdAt(entity.getCreatedAt().atOffset(ZoneOffset.UTC))
        .updatedAt(entity.getUpdatedAt().atOffset(ZoneOffset.UTC));
  }
}
