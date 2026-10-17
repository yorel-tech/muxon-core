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

import com.yorel.muxon.db.model.ProviderNetworkAllocationEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ProviderNetworkAllocationRepository
    extends JpaRepository<ProviderNetworkAllocationEntity, UUID> {

  Optional<ProviderNetworkAllocationEntity> findByFabricNetworkIdAndOwnerTypeAndOwnerId(
      UUID fabricNetworkId, String ownerType, UUID ownerId);

  boolean existsByFabricNetworkIdAndResourceTypeAndNumericValue(
      UUID fabricNetworkId, String resourceType, Integer numericValue);

  List<ProviderNetworkAllocationEntity> findByFabricNetworkIdAndResourceType(
      UUID fabricNetworkId, String resourceType);

  List<ProviderNetworkAllocationEntity> findByFabricNetworkIdAndResourceTypeAndStatus(
      UUID fabricNetworkId, String resourceType, String status);

  long countByFabricNetworkIdAndResourceTypeAndStatus(
      UUID fabricNetworkId, String resourceType, String status);
}
