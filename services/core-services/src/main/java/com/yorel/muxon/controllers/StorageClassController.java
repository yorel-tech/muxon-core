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

import com.yorel.muxon.api.StorageClassesApi;
import com.yorel.muxon.api.model.ProviderStorageList;
import com.yorel.muxon.api.model.StorageClass;
import com.yorel.muxon.api.model.StorageClassCreate;
import com.yorel.muxon.api.model.StorageClassList;
import com.yorel.muxon.api.model.StorageClassOverrides;
import com.yorel.muxon.api.model.StorageClassUpdate;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.ProviderStorageEntity;
import com.yorel.muxon.db.repository.ProviderStorageRepository;
import com.yorel.muxon.services.storage.ProviderStorageApiConverter;
import com.yorel.muxon.services.storage.ProviderStorageMappingService;
import com.yorel.muxon.services.storage.StorageClassesService;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StorageClassController implements StorageClassesApi {

  private final StorageClassesService storageClassesService;
  private final ProviderStorageRepository providerStorageRepository;
  private final ProviderStorageMappingService providerStorageMappingService;
  private final ProviderStorageApiConverter providerStorageApiConverter;

  public StorageClassController(
      StorageClassesService storageClassesService,
      ProviderStorageRepository providerStorageRepository,
      ProviderStorageMappingService providerStorageMappingService,
      ProviderStorageApiConverter providerStorageApiConverter) {
    this.storageClassesService = storageClassesService;
    this.providerStorageRepository = providerStorageRepository;
    this.providerStorageMappingService = providerStorageMappingService;
    this.providerStorageApiConverter = providerStorageApiConverter;
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_MANAGE)
  public ResponseEntity<StorageClass> createStorageClass(StorageClassCreate storageClassCreate) {
    StorageClass created = storageClassesService.createStorageClass(storageClassCreate);
    return ResponseEntity.status(201).body(created);
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_MANAGE)
  public ResponseEntity<Void> deleteStorageClass(String name) {
    storageClassesService.deleteStorageClass(name);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_READ)
  public ResponseEntity<StorageClass> getStorageClass(String name) {
    return ResponseEntity.ok(storageClassesService.getStorageClass(name));
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_READ)
  public ResponseEntity<StorageClassOverrides> getStorageClassOverrides(String name) {
    return ResponseEntity.ok(storageClassesService.getStorageClassOverrides(name));
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_READ)
  public ResponseEntity<StorageClassList> listStorageClasses(Integer page, Integer perPage) {
    return ResponseEntity.ok(storageClassesService.listStorageClasses(page, perPage));
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_READ)
  public ResponseEntity<ProviderStorageList> listProviderStorageForStorageClass(
      String name, Integer page, Integer perPage) {
    providerStorageMappingService.requireStorageClassExists(name);
    ProviderStorageMappingService.MappingBatchContext ctx =
        providerStorageMappingService.loadBatchContext();
    List<ProviderStorageEntity> filtered =
        providerStorageRepository.findAll().stream()
            .filter(e -> providerStorageMappingService.isMappedToStorageClass(e, name, ctx))
            .collect(Collectors.toList());
    return ResponseEntity.ok(providerStorageApiConverter.toPagedList(filtered, page, perPage, ctx));
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_EDIT)
  public ResponseEntity<StorageClass> replaceStorageClass(
      String name, StorageClassUpdate storageClassUpdate) {
    return ResponseEntity.ok(storageClassesService.replaceStorageClass(name, storageClassUpdate));
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_OVERRIDE_EDIT)
  public ResponseEntity<StorageClassOverrides> replaceStorageClassOverrides(
      String name, StorageClassOverrides storageClassOverrides) {
    return ResponseEntity.ok(
        storageClassesService.replaceStorageClassOverrides(name, storageClassOverrides));
  }

  @Override
  @RequiresPermission(Permission.Actions.STORAGE_CLASS_EDIT)
  public ResponseEntity<StorageClass> updateStorageClass(
      String name, StorageClassUpdate storageClassUpdate) {
    return ResponseEntity.ok(storageClassesService.updateStorageClass(name, storageClassUpdate));
  }
}
