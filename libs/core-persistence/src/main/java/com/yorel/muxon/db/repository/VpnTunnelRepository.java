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

import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface VpnTunnelRepository extends JpaRepository<VpnTunnelEntity, UUID> {

  List<VpnTunnelEntity> findByVpcId(UUID vpcId);

  boolean existsByVpcId(UUID vpcId);

  boolean existsByFloatingIpId(UUID floatingIpId);

  /** Edge nodes that serve at least one tunnel. */
  @Query(
      "SELECT DISTINCT n FROM NetworkEdgeNodeEntity n "
          + "WHERE n IN (SELECT t.networkEdgeNode FROM VpnTunnelEntity t WHERE t.status = 'ACTIVE')")
  List<NetworkEdgeNodeEntity> findServingEdgeNodes();

  /** Records which edge node serves the tunnel. */
  @Modifying
  @Query(
      "UPDATE VpnTunnelEntity e SET e.status = 'ACTIVE', e.networkEdgeNode = :node "
          + "WHERE e.id = :id")
  void markApplied(@Param("id") UUID id, @Param("node") NetworkEdgeNodeEntity node);

  /** The tunnel is on no edge node (any more), for example because its last subnet was deleted. */
  @Modifying
  @Query(
      "UPDATE VpnTunnelEntity e SET e.status = 'PENDING', e.networkEdgeNode = NULL, "
          + "e.connectionState = 'UNKNOWN' WHERE e.id = :id")
  void markNotApplied(@Param("id") UUID id);

  /** Only tunnels that never worked become {@code ERROR}; an active one keeps running. */
  @Modifying
  @Query(
      "UPDATE VpnTunnelEntity e SET e.status = 'ERROR' WHERE e.vpc.id = :vpcId "
          + "AND e.status = 'PENDING'")
  void markPendingFailed(@Param("vpcId") UUID vpcId);

  @Transactional
  @Modifying
  @Query(
      "UPDATE VpnTunnelEntity e SET e.connectionState = :state, e.connectionCheckedAt = :at "
          + "WHERE e.networkEdgeNode.id = :nodeId AND e.id IN :ids")
  void updateConnection(
      @Param("nodeId") UUID nodeId,
      @Param("ids") Collection<UUID> ids,
      @Param("state") String state,
      @Param("at") Instant at);

  /** For an edge node that does not answer. The time of the last answer stays. */
  @Transactional
  @Modifying
  @Query(
      "UPDATE VpnTunnelEntity e SET e.connectionState = 'UNKNOWN' "
          + "WHERE e.networkEdgeNode.id = :nodeId")
  void markConnectionUnknown(@Param("nodeId") UUID nodeId);
}
