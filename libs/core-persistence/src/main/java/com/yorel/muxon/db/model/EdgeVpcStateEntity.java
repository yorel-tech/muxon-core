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
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** What one edge node was last told about one VPC. Rows are created by the repository. */
@Entity
@Table(name = "edge_vpc_state")
public class EdgeVpcStateEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @Column(name = "id", updatable = false)
  private UUID id;

  @Column(name = "vpc_id", nullable = false, updatable = false)
  private UUID vpcId;

  @Column(name = "edge_node_id", nullable = false, updatable = false)
  private UUID edgeNodeId;

  @Column(nullable = false)
  private long generation;

  @Column(name = "content_digest")
  private String contentDigest;

  @Column(columnDefinition = "JSONB")
  @JdbcTypeCode(SqlTypes.JSON)
  private String attachments;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt = Instant.now();

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();

  public EdgeVpcStateEntity() {}

  public EdgeVpcStateEntity(UUID vpcId, UUID edgeNodeId) {
    this.vpcId = vpcId;
    this.edgeNodeId = edgeNodeId;
  }

  @PreUpdate
  protected void onUpdate() {
    updatedAt = Instant.now();
  }

  public UUID getId() {
    return id;
  }

  public UUID getVpcId() {
    return vpcId;
  }

  public UUID getEdgeNodeId() {
    return edgeNodeId;
  }

  public long getGeneration() {
    return generation;
  }

  public void setGeneration(long generation) {
    this.generation = generation;
  }

  public String getContentDigest() {
    return contentDigest;
  }

  public void setContentDigest(String contentDigest) {
    this.contentDigest = contentDigest;
  }

  public String getAttachments() {
    return attachments;
  }

  public void setAttachments(String attachments) {
    this.attachments = attachments;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }
}
