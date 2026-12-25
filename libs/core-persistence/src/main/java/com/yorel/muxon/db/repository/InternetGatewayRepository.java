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

import com.yorel.muxon.db.model.InternetGatewayEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface InternetGatewayRepository extends JpaRepository<InternetGatewayEntity, UUID> {

  Optional<InternetGatewayEntity> findByVpcId(UUID vpcId);

  boolean existsByVpcId(UUID vpcId);

  /** Records which edge node serves the resource. */
  @Modifying
  @Query(
      "UPDATE InternetGatewayEntity e SET e.status = :status, e.networkEdgeNode = :node WHERE e.id = :id")
  void markApplied(
      @Param("id") UUID id,
      @Param("status") String status,
      @Param("node") NetworkEdgeNodeEntity node);

  /** Only resources that never worked become {@code ERROR}; an active one keeps running. */
  @Modifying
  @Query(
      "UPDATE InternetGatewayEntity e SET e.status = 'ERROR' WHERE e.vpc.id = :vpcId AND e.status = 'PENDING'")
  void markPendingFailed(@Param("vpcId") UUID vpcId);
}
