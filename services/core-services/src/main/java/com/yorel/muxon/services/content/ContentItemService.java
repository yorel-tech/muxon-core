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
package com.yorel.muxon.services.content;

import com.yorel.muxon.api.model.ContentItem;
import com.yorel.muxon.api.model.ContentItemCreate;
import com.yorel.muxon.api.model.ContentItemCreateBase;
import com.yorel.muxon.api.model.ContentItemList;
import com.yorel.muxon.api.model.ContentItemUpdate;
import com.yorel.muxon.api.model.VmTemplateContentItemCreate;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import jakarta.transaction.Transactional;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

@Service
public class ContentItemService {

  private static final Logger log = LoggerFactory.getLogger(ContentItemService.class);

  private final ContentItemRepository contentItemRepository;
  private final ContentItemApiConverter converter;
  private final VmTemplateValidator vmTemplateValidator;
  private final ContentItemArtifactDeletionService contentItemArtifactDeletionService;
  private final ContentCopyCleanupService copyCleanupService;

  public ContentItemService(
      ContentItemRepository contentItemRepository,
      ContentItemApiConverter converter,
      VmTemplateValidator vmTemplateValidator,
      ContentItemArtifactDeletionService contentItemArtifactDeletionService,
      ContentCopyCleanupService copyCleanupService) {
    this.contentItemRepository = contentItemRepository;
    this.converter = converter;
    this.vmTemplateValidator = vmTemplateValidator;
    this.contentItemArtifactDeletionService = contentItemArtifactDeletionService;
    this.copyCleanupService = copyCleanupService;
  }

  public ContentItemList listByLibrary(UUID libraryId, Integer page, Integer perPage) {
    Pageable pageable = PageRequest.of(page - 1, perPage, Sort.by("name"));
    Page<ContentItemEntity> entityPage = contentItemRepository.findByLibraryId(libraryId, pageable);
    return converter.toPagedList(entityPage);
  }

  public ContentItemList list(UUID libraryId, String contentType, Integer page, Integer perPage) {
    Pageable pageable = PageRequest.of(page - 1, perPage, Sort.by("name"));
    Page<ContentItemEntity> entityPage;
    if (libraryId != null && contentType != null && !contentType.isBlank()) {
      entityPage =
          contentItemRepository.findByLibraryIdAndContentType(
              libraryId, contentType.toLowerCase(Locale.ROOT), pageable);
    } else if (libraryId != null) {
      entityPage = contentItemRepository.findByLibraryId(libraryId, pageable);
    } else if (contentType != null && !contentType.isBlank()) {
      entityPage =
          contentItemRepository.findByContentType(contentType.toLowerCase(Locale.ROOT), pageable);
    } else {
      entityPage = contentItemRepository.findAll(pageable);
    }
    return converter.toPagedList(entityPage);
  }

  public void assertItemInLibrary(UUID libraryId, UUID itemId) {
    ContentItemEntity entity =
        contentItemRepository
            .findById(itemId)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + itemId));
    if (!libraryId.equals(entity.getLibraryId())) {
      throw new EntityNotFoundException("Content item not found: " + itemId);
    }
  }

  public ContentItem get(UUID id) {
    ContentItemEntity entity =
        contentItemRepository
            .findById(id)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + id));
    return converter.toApi(entity);
  }

  @Transactional
  public ContentItem create(UUID libraryId, ContentItemCreate body) {
    if (body.getContentType() == null || body.getContentType().isBlank()) {
      throw new IllegalArgumentException("contentType is required");
    }
    log.debug(
        "create content item: libraryId={} contentType={} payloadType={}",
        libraryId,
        body.getContentType(),
        body.getClass().getName());

    if (!(body instanceof ContentItemCreateBase base)) {
      String msg =
          "Invalid content item create payload: unsupported Java type "
              + body.getClass().getName()
              + " for contentType="
              + body.getContentType();
      log.warn("{} libraryId={}", msg, libraryId);
      throw new IllegalArgumentException(msg);
    }
    ContentItemEntity entity = new ContentItemEntity();
    entity.setLibraryId(libraryId);
    entity.setName(base.getName());
    entity.setDescription(base.getDescription());
    entity.setContentType(body.getContentType().toLowerCase(Locale.ROOT));
    entity.setVersionLabel(base.getVersion());
    entity.setChecksum(base.getChecksum());
    entity.setChecksumAlgorithm(base.getChecksumAlgorithm());
    entity.setSourceUrl(base.getSourceUrl());
    entity.setSourceItemId(base.getSourceItemId());
    entity.setMetadata(base.getMetadata());
    entity.setContentStatus("pending");

    if ("vm_template".equalsIgnoreCase(entity.getContentType())) {
      if (!(body instanceof VmTemplateContentItemCreate vmBody)) {
        throw new IllegalArgumentException("vm_template item must include templateSpec");
      }
      vmTemplateValidator.validate(vmBody.getTemplateSpec());
      entity.setTemplateSpec(converter.toTemplateSpecMap(vmBody.getTemplateSpec()));
    }

    return converter.toApi(contentItemRepository.save(entity));
  }

  @Transactional
  public ContentItem replace(UUID id, ContentItemUpdate body) {
    ContentItemEntity entity =
        contentItemRepository
            .findById(id)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + id));
    entity.setName(body.getName() != null ? body.getName() : entity.getName());
    entity.setDescription(body.getDescription());
    entity.setVersionLabel(body.getVersion());
    entity.setChecksum(body.getChecksum());
    entity.setChecksumAlgorithm(body.getChecksumAlgorithm());
    entity.setSourceUrl(body.getSourceUrl());
    entity.setMetadata(body.getMetadata());
    return converter.toApi(contentItemRepository.save(entity));
  }

  @Transactional
  public ContentItem update(UUID id, ContentItemUpdate body) {
    ContentItemEntity entity =
        contentItemRepository
            .findById(id)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + id));
    if (body.getName() != null) {
      entity.setName(body.getName());
    }
    if (body.getDescription() != null) {
      entity.setDescription(body.getDescription());
    }
    if (body.getVersion() != null) {
      entity.setVersionLabel(body.getVersion());
    }
    if (body.getChecksum() != null) {
      entity.setChecksum(body.getChecksum());
    }
    if (body.getChecksumAlgorithm() != null) {
      entity.setChecksumAlgorithm(body.getChecksumAlgorithm());
    }
    if (body.getSourceUrl() != null) {
      entity.setSourceUrl(body.getSourceUrl());
    }
    if (body.getMetadata() != null) {
      entity.setMetadata(body.getMetadata());
    }
    return converter.toApi(contentItemRepository.save(entity));
  }

  @Transactional
  public void delete(UUID id) {
    ContentItemEntity entity =
        contentItemRepository
            .findById(id)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + id));
    copyCleanupService.removeItemCopies(entity);
    contentItemArtifactDeletionService.deleteStoredArtifacts(entity);
    contentItemRepository.deleteById(id);
  }

  @Transactional
  public void deleteInLibrary(UUID libraryId, UUID itemId) {
    ContentItemEntity entity =
        contentItemRepository
            .findById(itemId)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + itemId));
    if (!libraryId.equals(entity.getLibraryId())) {
      throw new EntityNotFoundException("Content item not found: " + itemId);
    }
    copyCleanupService.removeItemCopies(entity);
    contentItemArtifactDeletionService.deleteStoredArtifacts(entity);
    contentItemRepository.deleteById(itemId);
  }
}
