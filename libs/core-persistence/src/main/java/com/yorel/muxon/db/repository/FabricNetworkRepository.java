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

import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkStatus;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface FabricNetworkRepository extends JpaRepository<FabricNetworkEntity, UUID> {

  List<FabricNetworkEntity> findByNodeClusterId(UUID nodeClusterId);

  List<FabricNetworkEntity> findByNodeClusterIdAndStatus(
      UUID nodeClusterId, FabricNetworkStatus status);

  @Query(
      "SELECT f FROM FabricNetworkEntity f WHERE f.nodeCluster.id = :clusterId AND f.role = :role AND f.status = 'ACTIVE'")
  List<FabricNetworkEntity> findActiveByNodeClusterIdAndRole(
      @Param("clusterId") UUID clusterId, @Param("role") FabricNetworkRole role);

  @Modifying
  @Query(
      "DELETE FROM FabricNetworkEntity f WHERE f.nodeCluster.id IN "
          + "(SELECT c.id FROM NodeClusterEntity c WHERE c.provider.id = :providerId)")
  void deleteAllByProviderId(@Param("providerId") UUID providerId);

  boolean existsByNodeClusterIdAndName(UUID nodeClusterId, String name);
}
