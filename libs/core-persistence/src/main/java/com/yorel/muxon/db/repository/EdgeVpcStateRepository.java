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

import com.yorel.muxon.db.model.EdgeVpcStateEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface EdgeVpcStateRepository extends JpaRepository<EdgeVpcStateEntity, UUID> {

  List<EdgeVpcStateEntity> findByVpcId(UUID vpcId);

  @Modifying
  @Query(
      value =
          "INSERT INTO edge_vpc_state (vpc_id, edge_node_id) VALUES (:vpcId, :edgeNodeId) "
              + "ON CONFLICT (vpc_id, edge_node_id) DO NOTHING",
      nativeQuery = true)
  void createIfAbsent(@Param("vpcId") UUID vpcId, @Param("edgeNodeId") UUID edgeNodeId);

  /** Holds the row until the transaction ends, so one worker at a time talks about this VPC. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT s FROM EdgeVpcStateEntity s WHERE s.vpcId = :vpcId AND s.edgeNodeId = :edgeNodeId")
  Optional<EdgeVpcStateEntity> findForUpdate(
      @Param("vpcId") UUID vpcId, @Param("edgeNodeId") UUID edgeNodeId);

  /** VPCs that have something on an edge node, or should have. */
  @Query(
      value =
          "SELECT vpc_id FROM edge_vpc_state "
              + "UNION SELECT vpc_id FROM internet_gateway "
              + "UNION SELECT vpc_id FROM nat_gateway "
              + "UNION SELECT vpc_id FROM load_balancer "
              + "UNION SELECT vpc_id FROM vpn_tunnel "
              + "UNION SELECT s.vpc_id FROM floating_ip f "
              + "JOIN vms v ON v.id = f.associated_vm_id JOIN subnet s ON s.id = v.subnet_id",
      nativeQuery = true)
  List<UUID> findVpcIdsToReconcile();
}
