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

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Entity representing a compute profile (VM spec template). Compute profiles allow users to save
 * and reuse VM specifications.
 */
@Entity
@Table(name = "compute_profiles")
public class ComputeProfileEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @Column(name = "id", updatable = false, nullable = false)
  private UUID id;

  /** Tenant datacenter grant that owns this profile; null for system profiles */
  @Column(name = "tenant_datacenter_grant_id")
  private UUID tenantDatacenterGrantId;

  /** Profile name (unique within tenant datacenter grant) */
  @Column(name = "name", nullable = false)
  private String name;

  /** Whether this is a system-level profile (available to all tenants) */
  @Column(name = "is_system", nullable = false)
  private boolean isSystem;

  /** Profile description */
  @Column(name = "description")
  private String description;

  /** Full VM specification as JSONB */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "spec", nullable = false, columnDefinition = "JSONB")
  private String spec;

  /** Additional metadata as JSONB */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "metadata", columnDefinition = "JSONB")
  private Map<String, String> metadata;

  /** Searchable tags */
  @ElementCollection(fetch = FetchType.EAGER)
  @CollectionTable(name = "compute_profile_tags", joinColumns = @JoinColumn(name = "profile_id"))
  @Column(name = "tag")
  private List<String> tags;

  /** Creation timestamp */
  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  /** Last update timestamp */
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  /** Optimistic locking version */
  @Version private Long version;

  // Default constructor
  public ComputeProfileEntity() {}

  // Getters and Setters
  public UUID getId() {
    return id;
  }

  public void setId(UUID id) {
    this.id = id;
  }

  public UUID getTenantDatacenterGrantId() {
    return tenantDatacenterGrantId;
  }

  public void setTenantDatacenterGrantId(UUID tenantDatacenterGrantId) {
    this.tenantDatacenterGrantId = tenantDatacenterGrantId;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public String getSpec() {
    return spec;
  }

  public void setSpec(String spec) {
    this.spec = spec;
  }

  public Map<String, String> getMetadata() {
    return metadata;
  }

  public void setMetadata(Map<String, String> metadata) {
    this.metadata = metadata;
  }

  public List<String> getTags() {
    return tags;
  }

  public void setTags(List<String> tags) {
    this.tags = tags;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(Instant createdAt) {
    this.createdAt = createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public void setUpdatedAt(Instant updatedAt) {
    this.updatedAt = updatedAt;
  }

  public Long getVersion() {
    return version;
  }

  public void setVersion(Long version) {
    this.version = version;
  }

  public boolean isSystem() {
    return isSystem;
  }

  public void setSystem(boolean system) {
    isSystem = system;
  }
}
