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
package com.yorel.muxon.worker.executors;

import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.ProviderNetworkAllocationEntity;
import com.yorel.muxon.db.repository.ProviderNetworkAllocationRepository;
import jakarta.persistence.EntityManager;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * JPA {@link VlanAllocationStore}. Each insert is its own transaction so a lost race rolls back.
 */
@Component
public class JpaVlanAllocationStore implements VlanAllocationStore {

  private static final String RESOURCE_VLAN = "VLAN";
  private static final String OWNER_SUBNET = "SUBNET";

  private final ProviderNetworkAllocationRepository repository;
  private final EntityManager entityManager;

  public JpaVlanAllocationStore(
      ProviderNetworkAllocationRepository repository, EntityManager entityManager) {
    this.repository = repository;
    this.entityManager = entityManager;
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<Integer> findOwnerVlan(UUID fabricNetworkId, UUID ownerId) {
    return repository
        .findByFabricNetworkIdAndOwnerTypeAndOwnerId(fabricNetworkId, OWNER_SUBNET, ownerId)
        .map(ProviderNetworkAllocationEntity::getNumericValue);
  }

  @Override
  @Transactional(readOnly = true)
  public Set<Integer> usedVlans(UUID fabricNetworkId) {
    return repository.findByFabricNetworkIdAndResourceType(fabricNetworkId, RESOURCE_VLAN).stream()
        .map(ProviderNetworkAllocationEntity::getNumericValue)
        .collect(Collectors.toUnmodifiableSet());
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean insertReserved(UUID fabricNetworkId, UUID ownerId, int vlan) {
    ProviderNetworkAllocationEntity row = new ProviderNetworkAllocationEntity();
    row.setFabricNetwork(entityManager.getReference(FabricNetworkEntity.class, fabricNetworkId));
    row.setResourceType(RESOURCE_VLAN);
    row.setNumericValue(vlan);
    row.setOwnerType(OWNER_SUBNET);
    row.setOwnerId(ownerId);
    row.setStatus(VlanReservationService.STATUS_RESERVED);
    repository.saveAndFlush(row);
    return true;
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void updateStatus(UUID fabricNetworkId, UUID ownerId, String status) {
    repository
        .findByFabricNetworkIdAndOwnerTypeAndOwnerId(fabricNetworkId, OWNER_SUBNET, ownerId)
        .ifPresent(
            row -> {
              row.setStatus(status);
              repository.save(row);
            });
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void delete(UUID fabricNetworkId, UUID ownerId) {
    repository
        .findByFabricNetworkIdAndOwnerTypeAndOwnerId(fabricNetworkId, OWNER_SUBNET, ownerId)
        .ifPresent(row -> repository.delete(row));
  }
}
