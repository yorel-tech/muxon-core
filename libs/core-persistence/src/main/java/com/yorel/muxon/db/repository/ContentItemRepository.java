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
package com.yorel.muxon.db.repository;

import com.yorel.muxon.db.model.ContentItemEntity;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ContentItemRepository extends JpaRepository<ContentItemEntity, UUID> {
  List<ContentItemEntity> findByLibraryId(UUID libraryId);

  Page<ContentItemEntity> findByLibraryId(UUID libraryId, Pageable pageable);

  Page<ContentItemEntity> findByLibraryIdAndContentType(
      UUID libraryId, String contentType, Pageable pageable);

  /** VM templates with this name in the libraries of the given tenants. */
  @Query(
      "SELECT i FROM ContentItemEntity i, ContentLibraryEntity l "
          + "WHERE i.libraryId = l.id AND l.tenantId IN :tenantIds "
          + "AND LOWER(i.contentType) = 'vm_template' AND i.name = :name")
  List<ContentItemEntity> findTemplatesByName(
      @Param("tenantIds") Collection<UUID> tenantIds, @Param("name") String name);

  Page<ContentItemEntity> findByContentType(String contentType, Pageable pageable);
}
