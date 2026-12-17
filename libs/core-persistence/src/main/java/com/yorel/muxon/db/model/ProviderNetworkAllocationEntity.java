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
package com.yorel.muxon.db.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Transactional provider-resource allocation per fabric network.
 *
 * <p>Backs bridge/VLAN segment allocation: each subnet in {@code BRIDGE_VLAN} mode reserves one
 * VLAN tag. The {@code uq_pna_fabric_resource_value} unique constraint is the final race guard —
 * concurrent reservations of the same tag fail with a unique violation and exactly one transaction
 * wins. Lifecyle: {@code RESERVED} → {@code ACTIVE} → {@code RELEASING} (row deleted on release).
 */
@Entity
@Table(name = "provider_network_allocation")
public class ProviderNetworkAllocationEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @Column(name = "id", updatable = false)
  private UUID id;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "fabric_network_id", nullable = false)
  private FabricNetworkEntity fabricNetwork;

  @Column(name = "resource_type", nullable = false)
  private String resourceType = "VLAN";

  @Column(name = "numeric_value", nullable = false)
  private Integer numericValue;

  @Column(name = "owner_type", nullable = false)
  private String ownerType = "SUBNET";

  @Column(name = "owner_id", nullable = false)
  private UUID ownerId;

  @Column(nullable = false)
  private String status = "RESERVED";

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  public ProviderNetworkAllocationEntity() {}

  @PrePersist
  protected void onCreate() {
    this.createdAt = Instant.now();
    this.updatedAt = Instant.now();
  }

  @PreUpdate
  protected void onUpdate() {
    this.updatedAt = Instant.now();
  }

  public UUID getId() {
    return id;
  }

  public void setId(UUID id) {
    this.id = id;
  }

  public FabricNetworkEntity getFabricNetwork() {
    return fabricNetwork;
  }

  public void setFabricNetwork(FabricNetworkEntity fabricNetwork) {
    this.fabricNetwork = fabricNetwork;
  }

  public String getResourceType() {
    return resourceType;
  }

  public void setResourceType(String resourceType) {
    this.resourceType = resourceType;
  }

  public Integer getNumericValue() {
    return numericValue;
  }

  public void setNumericValue(Integer numericValue) {
    this.numericValue = numericValue;
  }

  public String getOwnerType() {
    return ownerType;
  }

  public void setOwnerType(String ownerType) {
    this.ownerType = ownerType;
  }

  public UUID getOwnerId() {
    return ownerId;
  }

  public void setOwnerId(UUID ownerId) {
    this.ownerId = ownerId;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public void setUpdatedAt(Instant updatedAt) {
    this.updatedAt = updatedAt;
  }
}
