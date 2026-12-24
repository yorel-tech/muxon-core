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

import com.yorel.muxon.db.model.PublicIpPoolEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface PublicIpPoolRepository extends JpaRepository<PublicIpPoolEntity, UUID> {

  List<PublicIpPoolEntity> findByDatacenterId(UUID datacenterId);

  boolean existsByDatacenterId(UUID datacenterId);

  @Query(
      "SELECT p FROM PublicIpPoolEntity p WHERE p.datacenter.id = :datacenterId AND p.status = 'ACTIVE' AND p.allocatedIps < p.totalIps")
  List<PublicIpPoolEntity> findAvailableByDatacenterId(@Param("datacenterId") UUID datacenterId);

  /** Holds the pool so two requests cannot pick the same address. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT p FROM PublicIpPoolEntity p WHERE p.id = :id")
  Optional<PublicIpPoolEntity> findForUpdate(@Param("id") UUID id);

  boolean existsByDatacenterIdAndCidr(UUID datacenterId, String cidr);
}
