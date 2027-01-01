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

import com.yorel.muxon.db.model.NodeEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface NodeRepository extends JpaRepository<NodeEntity, java.util.UUID> {

  /** Find all nodes for a given provider. */
  List<NodeEntity> findByProviderId(UUID providerId);

  List<NodeEntity> findByCluster_IdIn(Collection<UUID> clusterIds);

  @Query(
      "SELECT COUNT(n) FROM NodeEntity n WHERE n.cluster.id ="
          + " (SELECT d.nodeCluster.id FROM DatacenterEntity d WHERE d.id = :datacenterId)")
  long countByDatacenter(@Param("datacenterId") UUID datacenterId);

  Optional<NodeEntity> findByProvider_IdAndExternalId(UUID providerId, String externalId);

  /** The nodes of the cluster behind the datacenter of a tenant's grant. */
  @Query(
      "SELECT n FROM NodeEntity n, TenantDatacenterGrantEntity g "
          + "WHERE g.id = :grantId AND n.cluster.id = g.datacenter.nodeCluster.id")
  List<NodeEntity> findByGrantId(@Param("grantId") UUID grantId);
}
