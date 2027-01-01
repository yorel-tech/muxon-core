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
import com.yorel.muxon.db.model.StorageOverrideEntity;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.services.storage.DefaultStorageClassService;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller for storage override operations.
 *
 * <p>Provides endpoints to manage manual storage class to provider storage mappings.
 */
@RestController
@RequestMapping("/api/v1/storage-overrides")
public class StorageOverrideController {

  private static final Logger log = LoggerFactory.getLogger(StorageOverrideController.class);

  private final StorageOverrideRepository overrideRepository;

  private final DefaultStorageClassService defaults;

  public StorageOverrideController(
      StorageOverrideRepository overrideRepository, DefaultStorageClassService defaults) {
    this.overrideRepository = overrideRepository;
    this.defaults = defaults;
  }

  /**
   * Get all storage overrides.
   *
   * @return list of all storage overrides
   */
  @GetMapping
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_READ)
  public ResponseEntity<List<StorageOverrideEntity>> getAllOverrides() {
    log.debug("Getting all storage overrides");
    List<StorageOverrideEntity> overrides = overrideRepository.findAll();
    return ResponseEntity.ok(overrides);
  }

  /**
   * Get storage override by ID.
   *
   * @param id override ID
   * @return storage override entity
   */
  @GetMapping("/{id}")
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_READ)
  public ResponseEntity<StorageOverrideEntity> getOverride(@PathVariable UUID id) {
    log.debug("Getting storage override {}", id);
    Optional<StorageOverrideEntity> override = overrideRepository.findById(id);
    return override.map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
  }

  /**
   * Get overrides for a storage class.
   *
   * @param storageClassName storage class name
   * @return list of overrides for the storage class
   */
  @GetMapping("/storage-class/{storageClassName}")
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_READ)
  public ResponseEntity<List<StorageOverrideEntity>> getOverridesByStorageClass(
      @PathVariable String storageClassName) {
    log.debug("Getting overrides for storage class {}", storageClassName);
    List<StorageOverrideEntity> overrides =
        overrideRepository.findByStorageClassName(storageClassName);
    return ResponseEntity.ok(overrides);
  }

  /**
   * Get overrides for a provider type.
   *
   * @param providerType provider type
   * @return list of overrides for the provider type
   */
  @GetMapping("/provider-type/{providerType}")
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_READ)
  public ResponseEntity<List<StorageOverrideEntity>> getOverridesByProviderType(
      @PathVariable String providerType) {
    log.debug("Getting overrides for provider type {}", providerType);
    List<StorageOverrideEntity> overrides = overrideRepository.findByProviderType(providerType);
    return ResponseEntity.ok(overrides);
  }

  /**
   * Create a new storage override.
   *
   * @param override storage override to create
   * @return created storage override
   */
  @PostMapping
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_MANAGE)
  public ResponseEntity<StorageOverrideEntity> createOverride(
      @RequestBody StorageOverrideEntity override) {
    log.info(
        "Creating storage override: class={}, provider={}",
        override.getStorageClassName(),
        override.getProviderType());

    // Check if override already exists
    if (overrideRepository.existsByStorageClassNameAndProviderType(
        override.getStorageClassName(), override.getProviderType())) {
      log.warn(
          "Override already exists for storage class {} and provider type {}",
          override.getStorageClassName(),
          override.getProviderType());
      return ResponseEntity.badRequest().build();
    }

    StorageOverrideEntity created = overrideRepository.save(override);
    return ResponseEntity.ok(created);
  }

  /**
   * Update an existing storage override.
   *
   * @param id override ID
   * @param override updated override data
   * @return updated storage override
   */
  @PutMapping("/{id}")
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_EDIT)
  public ResponseEntity<StorageOverrideEntity> updateOverride(
      @PathVariable UUID id, @RequestBody StorageOverrideEntity override) {
    log.info("Updating storage override {}", id);

    Optional<StorageOverrideEntity> existingOpt = overrideRepository.findById(id);
    if (existingOpt.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    StorageOverrideEntity existing = existingOpt.get();
    if (override.getProviderStorageNames() == null
        || override.getProviderStorageNames().isEmpty()) {
      requireNotDefault(existing);
    }
    existing.setProviderStorageNames(override.getProviderStorageNames());
    existing.setPriority(override.getPriority());

    StorageOverrideEntity updated = overrideRepository.save(existing);
    return ResponseEntity.ok(updated);
  }

  /**
   * Delete a storage override.
   *
   * @param id override ID
   * @return no content
   */
  @DeleteMapping("/{id}")
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_MANAGE)
  public ResponseEntity<Void> deleteOverride(@PathVariable UUID id) {
    log.info("Deleting storage override {}", id);

    Optional<StorageOverrideEntity> override = overrideRepository.findById(id);
    if (override.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    requireNotDefault(override.get());
    overrideRepository.deleteById(id);
    return ResponseEntity.noContent().build();
  }

  /** New VMs of a datacenter could still need the storage of this override. */
  private void requireNotDefault(StorageOverrideEntity override) {
    defaults.requireNotDefault(
        override.getStorageClassName(),
        Set.of(override.getProviderType().toLowerCase(Locale.ROOT)));
  }
}
