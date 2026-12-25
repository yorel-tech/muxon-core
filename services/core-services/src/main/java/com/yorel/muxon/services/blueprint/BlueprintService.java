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
import com.yorel.muxon.api.model.BlueprintInput;
import com.yorel.muxon.api.model.BlueprintWrite;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.BlueprintEntity;
import com.yorel.muxon.db.repository.BlueprintRepository;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.Input;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Stores a tenant's blueprints. */
@Service
public class BlueprintService {

  private final BlueprintRepository blueprintRepository;
  private final ObjectMapper objectMapper;

  public BlueprintService(BlueprintRepository blueprintRepository, ObjectMapper objectMapper) {
    this.blueprintRepository = blueprintRepository;
    this.objectMapper = objectMapper;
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
    BlueprintParser.parse(request.getDefinition());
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
        .inputs(
            BlueprintParser.parse(entity.getDefinition()).inputs().values().stream()
                .map(this::toApi)
                .toList())
        .createdAt(entity.getCreatedAt().atOffset(ZoneOffset.UTC))
        .updatedAt(entity.getUpdatedAt().atOffset(ZoneOffset.UTC));
  }

  private BlueprintInput toApi(Input input) {
    return new BlueprintInput()
        .name(input.name())
        .type(BlueprintInput.TypeEnum.fromValue(input.type().yamlName()))
        .title(input.title())
        .description(input.description())
        .required(input.defaultValue() == null)
        .secret(input.secret())
        ._default(plain(input.defaultValue()))
        .options(input.options().stream().map(this::plain).toList())
        .minimum(input.minimum())
        .maximum(input.maximum());
  }

  private Object plain(JsonNode value) {
    return value == null ? null : objectMapper.treeToValue(value, Object.class);
  }
}
