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

import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface TenantDatacenterGrantRepository
    extends JpaRepository<TenantDatacenterGrantEntity, UUID> {

  /** The datacenter name of a grant. */
  interface GrantDatacenterName {
    UUID getGrantId();

    String getDatacenterName();
  }

  @Query(
      "SELECT g.id AS grantId, g.datacenter.name AS datacenterName "
          + "FROM TenantDatacenterGrantEntity g WHERE g.id IN :grantIds")
  List<GrantDatacenterName> findDatacenterNames(@Param("grantIds") Collection<UUID> grantIds);

  Page<TenantDatacenterGrantEntity> findByTenant_Id(UUID tenantId, Pageable pageable);

  List<TenantDatacenterGrantEntity> findByTenant_Id(UUID tenantId);

  List<TenantDatacenterGrantEntity> findByDatacenter_Id(UUID datacenterId);

  /** Find a grant and lock its row, as creating a VM does. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT g FROM TenantDatacenterGrantEntity g WHERE g.id = :id")
  Optional<TenantDatacenterGrantEntity> findByIdForUpdate(@Param("id") UUID id);

  Optional<TenantDatacenterGrantEntity> findByTenant_IdAndDatacenter_Id(
      UUID tenantId, UUID datacenterId);

  Optional<TenantDatacenterGrantEntity> findByIdAndTenant_Id(UUID grantId, UUID tenantId);

  long countByTenant_Id(UUID tenantId);
}
