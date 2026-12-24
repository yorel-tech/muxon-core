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

import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.FloatingIpEntity.FloatingIpStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface FloatingIpRepository extends JpaRepository<FloatingIpEntity, UUID> {

  List<FloatingIpEntity> findByTenantId(UUID tenantId);

  boolean existsByDatacenterId(UUID datacenterId);

  List<FloatingIpEntity> findByTenantIdAndDatacenterId(UUID tenantId, UUID datacenterId);

  List<FloatingIpEntity> findByTenantIdAndStatus(UUID tenantId, FloatingIpStatus status);

  Optional<FloatingIpEntity> findByAssociatedVmId(UUID vmId);

  List<FloatingIpEntity> findByPublicIpPoolId(UUID publicIpPoolId);

  /** Floating IPs whose VM is in the VPC and in the floating IP's own datacenter. */
  @Query(
      "SELECT f FROM FloatingIpEntity f, VmEntity v, SubnetEntity s "
          + "WHERE f.associatedVmId = v.id AND v.subnetId = s.id AND s.vpc.id = :vpcId "
          + "AND s.datacenter.id = :datacenterId AND f.datacenter.id = :datacenterId")
  List<FloatingIpEntity> findAssociatedInVpc(
      @Param("vpcId") UUID vpcId, @Param("datacenterId") UUID datacenterId);
}
