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

import com.yorel.muxon.db.model.SecurityGroupEntity;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface SecurityGroupRepository extends JpaRepository<SecurityGroupEntity, UUID> {

  List<SecurityGroupEntity> findByVpcId(UUID vpcId);

  boolean existsByVpcIdAndName(UUID vpcId, String name);

  /** How many of the security groups are in the same VPC as the subnet. */
  @Query(
      "SELECT COUNT(g) FROM SecurityGroupEntity g, SubnetEntity s "
          + "WHERE g.id IN :ids AND s.id = :subnetId AND g.vpc.id = s.vpc.id")
  long countInVpcOfSubnet(@Param("ids") Collection<UUID> ids, @Param("subnetId") UUID subnetId);
}
