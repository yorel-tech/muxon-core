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

import com.yorel.muxon.api.TenantContentLibrariesApi;
import com.yorel.muxon.api.model.ContentItemDistributionList;
import com.yorel.muxon.api.model.ContentLibrary;
import com.yorel.muxon.api.model.ContentLibraryCreate;
import com.yorel.muxon.api.model.ContentLibraryDistribution;
import com.yorel.muxon.api.model.ContentLibraryDistributionList;
import com.yorel.muxon.api.model.ContentLibraryList;
import com.yorel.muxon.api.model.ContentLibraryUpdate;
import com.yorel.muxon.api.model.ContentReplicateResponse;
import com.yorel.muxon.api.model.PublishRequest;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.content.ContentLibraryDistributionItemService;
import com.yorel.muxon.services.content.ContentLibraryPublishService;
import com.yorel.muxon.services.content.ContentLibraryReplicateService;
import com.yorel.muxon.services.content.ContentLibraryService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TenantContentLibrariesController implements TenantContentLibrariesApi {

  private final ContentLibraryService contentLibraryService;
  private final ContentLibraryPublishService contentLibraryPublishService;
  private final ContentLibraryReplicateService contentLibraryReplicateService;
  private final ContentLibraryDistributionItemService contentLibraryDistributionItemService;

  public TenantContentLibrariesController(
      ContentLibraryService contentLibraryService,
      ContentLibraryPublishService contentLibraryPublishService,
      ContentLibraryReplicateService contentLibraryReplicateService,
      ContentLibraryDistributionItemService contentLibraryDistributionItemService) {
    this.contentLibraryService = contentLibraryService;
    this.contentLibraryPublishService = contentLibraryPublishService;
    this.contentLibraryReplicateService = contentLibraryReplicateService;
    this.contentLibraryDistributionItemService = contentLibraryDistributionItemService;
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<ContentLibrary> createTenantContentLibrary(
      UUID tenantId, ContentLibraryCreate contentLibraryCreate) {
    return ResponseEntity.status(201)
        .body(contentLibraryService.create(contentLibraryCreate, tenantId));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<Void> deleteTenantContentLibrary(UUID tenantId, UUID libraryId) {
    contentLibraryService.requireWriteAccess(tenantId, libraryId);
    contentLibraryService.delete(libraryId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_READ)
  public ResponseEntity<ContentLibrary> getTenantContentLibrary(UUID tenantId, UUID libraryId) {
    contentLibraryService.requireReadAccess(tenantId, libraryId);
    return ResponseEntity.ok(contentLibraryService.get(libraryId));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_READ)
  public ResponseEntity<ContentLibraryList> listTenantContentLibraries(
      UUID tenantId, Integer page, Integer perPage) {
    return ResponseEntity.ok(contentLibraryService.listVisibleToTenant(tenantId, page, perPage));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_READ)
  public ResponseEntity<ContentLibraryDistributionList> listTenantContentLibraryDistributions(
      UUID tenantId, UUID libraryId) {
    contentLibraryService.requireReadAccess(tenantId, libraryId);
    return ResponseEntity.ok(
        contentLibraryPublishService.listForTenantLibrary(tenantId, libraryId));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_READ)
  public ResponseEntity<ContentItemDistributionList> listTenantContentLibraryDistributionItems(
      UUID tenantId,
      UUID libraryId,
      UUID distributionId,
      String status,
      Integer page,
      Integer perPage) {
    contentLibraryService.requireReadAccess(tenantId, libraryId);
    return ResponseEntity.ok(
        contentLibraryDistributionItemService.listForTenantLibrary(
            tenantId, libraryId, distributionId, status, page, perPage));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<ContentLibraryDistribution> publishTenantContentLibrary(
      UUID tenantId, UUID libraryId, PublishRequest publishRequest) {
    return ResponseEntity.status(201)
        .body(contentLibraryPublishService.publishTenant(tenantId, libraryId, publishRequest));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<ContentLibrary> replaceTenantContentLibrary(
      UUID tenantId, UUID libraryId, ContentLibraryUpdate contentLibraryUpdate) {
    contentLibraryService.requireWriteAccess(tenantId, libraryId);
    return ResponseEntity.ok(contentLibraryService.replace(libraryId, contentLibraryUpdate));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<ContentReplicateResponse> replicateTenantContentLibraryDistribution(
      UUID tenantId, UUID libraryId, UUID distributionId) {
    contentLibraryService.requireWriteAccess(tenantId, libraryId);
    return ResponseEntity.accepted()
        .body(contentLibraryReplicateService.replicateToProviderStorage(libraryId, distributionId));
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<Void> unpublishTenantContentLibraryDistribution(
      UUID tenantId, UUID libraryId, UUID distributionId) {
    contentLibraryPublishService.unpublishTenant(tenantId, libraryId, distributionId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.CONTENT_LIBRARY_WRITE)
  public ResponseEntity<ContentLibrary> updateTenantContentLibrary(
      UUID tenantId, UUID libraryId, ContentLibraryUpdate contentLibraryUpdate) {
    contentLibraryService.requireWriteAccess(tenantId, libraryId);
    return ResponseEntity.ok(contentLibraryService.update(libraryId, contentLibraryUpdate));
  }
}
