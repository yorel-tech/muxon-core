/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import com.yorel.muxon.api.enums.CatalogContributionStatus;
import com.yorel.muxon.api.enums.CatalogItemType;
import com.yorel.muxon.api.enums.ResourceTypeStatus;
import com.yorel.muxon.db.model.PluginCatalogContributionEntity;
import com.yorel.muxon.db.model.PluginEntity;
import com.yorel.muxon.db.model.PluginUiModuleEntity;
import com.yorel.muxon.db.model.ResourceTypeDefinitionEntity;
import com.yorel.muxon.db.repository.PluginCatalogContributionRepository;
import com.yorel.muxon.db.repository.PluginUiModuleRepository;
import com.yorel.muxon.db.repository.ResourceTypeDefinitionRepository;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.Module;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Stores what an active plugin adds: kinds of resources, catalog items and pages. It runs in the
 * transaction of the activation, so that a plugin has all of it or nothing.
 */
@Component
class PluginContributions {

  static final String MODULES_PATH = "/api/v1/ui/modules/";

  private final ResourceTypeDefinitionRepository resourceTypes;
  private final PluginUiModuleRepository modules;
  private final PluginCatalogContributionRepository catalogItems;
  private final JdbcTemplate db;
  private final boolean approvalRequired;

  PluginContributions(
      ResourceTypeDefinitionRepository resourceTypes,
      PluginUiModuleRepository modules,
      PluginCatalogContributionRepository catalogItems,
      JdbcTemplate db,
      @Value("${muxon.plugins.catalog.approval-required:false}") boolean approvalRequired) {
    this.resourceTypes = resourceTypes;
    this.modules = modules;
    this.catalogItems = catalogItems;
    this.db = db;
    this.approvalRequired = approvalRequired;
  }

  void activate(
      PluginEntity plugin,
      PluginManifest manifest,
      Set<String> accepted,
      Map<String, byte[]> code) {
    change(plugin, manifest, accepted, accepted, code);
  }

  /**
   * @param added the accepted types that are new, whose additions are stored now
   */
  void change(
      PluginEntity plugin,
      PluginManifest manifest,
      Set<String> accepted,
      Set<String> added,
      Map<String, byte[]> code) {
    if (added.contains(PluginManifest.UI) || !accepted.contains(PluginManifest.UI)) {
      modules.deleteAll(modules.findByPluginId(plugin.getId()));
      modules.flush();
    }
    if (added.contains(PluginManifest.UI)) {
      manifest.modules().forEach(module -> save(plugin, module, code.get(module.id())));
    }
    for (PluginManifest.Capability capability : manifest.capabilities()) {
      if (!added.contains(capability.type())) {
        continue;
      }
      switch (capability.type()) {
        case "resource-provider" -> addKinds(plugin, capability.config());
        case "service", "runtime" -> addCatalogItems(plugin, capability.config());
        default -> {}
      }
    }
  }

  private void save(PluginEntity plugin, Module module, byte[] code) {
    String hash = sha256(code);
    PluginUiModuleEntity entity = new PluginUiModuleEntity();
    entity.setPlugin(plugin);
    entity.setModuleId(module.id());
    entity.setDisplayName(module.displayName());
    entity.setPlace(module.place());
    entity.setNavGroup(module.group());
    entity.setModuleUrl(MODULES_PATH + hash + ".js");
    entity.setCodeHash(hash);
    entity.setRequiredPermissions(module.requiredPermissions());
    entity.setTargetKinds(module.targetKinds());
    modules.saveAndFlush(entity);
    // Not in the entity, so that a list of modules does not load megabytes.
    db.update("UPDATE plugin_ui_modules SET code = ? WHERE id = ?", code, entity.getId());
  }

  private static String sha256(byte[] code) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void addKinds(PluginEntity plugin, Map<String, Object> config) {
    for (String kind : texts(config.get("kinds"))) {
      ResourceTypeDefinitionEntity definition =
          resourceTypes.findByKind(kind).orElseGet(ResourceTypeDefinitionEntity::new);
      PluginEntity owner = definition.getPlugin();
      // Another version of the same plugin hands its kinds over.
      if (owner != null
          && !owner.getName().equals(plugin.getName())
          && definition.getStatus() == ResourceTypeStatus.ACTIVE) {
        throw new PluginRegistrationException(
            "The kind '%s' belongs to the plugin %s".formatted(kind, owner.getName()));
      }
      definition.setPlugin(plugin);
      definition.setKind(kind);
      definition.setPluralKind(kind + "s");
      definition.setSchema(
          config.get("schemas") instanceof Map<?, ?> schemas ? map(schemas.get(kind)) : Map.of());
      List<String> operations = texts(config.get("supportedOperations"));
      definition.setSupportedOperations(
          operations.isEmpty() ? List.of("CREATE", "READ", "DELETE", "LIST") : operations);
      definition.setStatus(ResourceTypeStatus.ACTIVE);
      resourceTypes.saveAndFlush(definition);
    }
  }

  private void addCatalogItems(PluginEntity plugin, Map<String, Object> config) {
    if (!(config.get("catalog") instanceof List<?> items)) {
      return;
    }
    List<PluginCatalogContributionEntity> existing = catalogItems.findByPluginId(plugin.getId());
    for (Object entry : items) {
      Map<String, Object> item = map(entry);
      if (item.get("name") == null) {
        throw new PluginRegistrationException("A catalog item of the plugin has no name");
      }
      String name = item.get("name").toString();
      PluginCatalogContributionEntity entity =
          existing.stream()
              .filter(c -> name.equals(c.getName()))
              .findFirst()
              .orElseGet(PluginCatalogContributionEntity::new);
      entity.setPlugin(plugin);
      entity.setName(name);
      entity.setDisplayName(item.getOrDefault("displayName", name).toString());
      entity.setDescription(text(item.get("description")));
      entity.setCatalogItemType(type(text(item.get("type"))));
      entity.setTargetCapability(text(item.get("targetCapability")));
      entity.setConfigSchema(map(item.get("configSchema")));
      entity.setStatus(
          approvalRequired
              ? CatalogContributionStatus.PENDING_APPROVAL
              : CatalogContributionStatus.ACTIVE);
      catalogItems.save(entity);
    }
    catalogItems.flush();
  }

  private static CatalogItemType type(String type) {
    return switch (type == null ? "" : type) {
      case "runtime-offering" -> CatalogItemType.RUNTIME_OFFERING;
      case "stack-blueprint" -> CatalogItemType.STACK_BLUEPRINT;
      default -> CatalogItemType.SERVICE_OFFERING;
    };
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private static List<String> texts(Object value) {
    return value instanceof List<?> list ? list.stream().map(Object::toString).toList() : List.of();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
  }
}
