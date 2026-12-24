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
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A snapshot of a whole VM, held by the hypervisor. */
@Entity
@Table(name = "vm_snapshots")
public class VmSnapshotEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  private UUID id;

  @Column(name = "vm_id", nullable = false, updatable = false)
  private UUID vmId;

  @Column(name = "name", nullable = false)
  private String name;

  @Column(name = "description")
  private String description;

  @Column(name = "include_memory", nullable = false)
  private boolean includeMemory;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false)
  private VmSnapshotStatus status;

  /** Set once the hypervisor has finished taking the snapshot. */
  @Column(name = "complete", nullable = false)
  private boolean complete;

  /** The VM's spec when the snapshot was taken, which a revert records again. */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "vm_spec", nullable = false, columnDefinition = "jsonb")
  private String vmSpec;

  @JdbcTypeCode(SqlTypes.ARRAY)
  @Column(name = "attached_iso_item_ids", columnDefinition = "uuid[]")
  private List<UUID> attachedIsoItemIds;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "install", columnDefinition = "jsonb")
  private String install;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @PrePersist
  void onCreate() {
    if (createdAt == null) {
      createdAt = Instant.now();
    }
  }

  public UUID getId() {
    return id;
  }

  public void setId(UUID id) {
    this.id = id;
  }

  public UUID getVmId() {
    return vmId;
  }

  public void setVmId(UUID vmId) {
    this.vmId = vmId;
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

  public boolean isIncludeMemory() {
    return includeMemory;
  }

  public void setIncludeMemory(boolean includeMemory) {
    this.includeMemory = includeMemory;
  }

  public VmSnapshotStatus getStatus() {
    return status;
  }

  public void setStatus(VmSnapshotStatus status) {
    this.status = status;
  }

  public boolean isComplete() {
    return complete;
  }

  public void setComplete(boolean complete) {
    this.complete = complete;
  }

  public String getVmSpec() {
    return vmSpec;
  }

  public void setVmSpec(String vmSpec) {
    this.vmSpec = vmSpec;
  }

  public List<UUID> getAttachedIsoItemIds() {
    return attachedIsoItemIds;
  }

  public void setAttachedIsoItemIds(List<UUID> attachedIsoItemIds) {
    this.attachedIsoItemIds = attachedIsoItemIds;
  }

  public String getInstall() {
    return install;
  }

  public void setInstall(String install) {
    this.install = install;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(Instant createdAt) {
    this.createdAt = createdAt;
  }
}
