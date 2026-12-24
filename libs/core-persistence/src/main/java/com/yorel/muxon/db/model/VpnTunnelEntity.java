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
import jakarta.persistence.Convert;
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
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Site-to-site IPsec tunnel from a VPC to a remote gateway. */
@Entity
@Table(name = "vpn_tunnel")
public class VpnTunnelEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @Column(name = "id", updatable = false)
  private UUID id;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "vpc_id", nullable = false)
  private VpcEntity vpc;

  /** Public address of this end. It also decides which datacenter serves the tunnel. */
  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "floating_ip_id", nullable = false)
  private FloatingIpEntity floatingIp;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "network_edge_node_id")
  private NetworkEdgeNodeEntity networkEdgeNode;

  @Column(nullable = false)
  private String name;

  @Column(nullable = false)
  private String type = "IPSEC";

  @Column(name = "peer_address", nullable = false)
  private String peerAddress;

  /** Identity the peer sends. Null means its address. */
  @Column(name = "peer_id")
  private String peerId;

  @Column(name = "remote_cidrs", nullable = false, columnDefinition = "TEXT[]")
  @JdbcTypeCode(SqlTypes.ARRAY)
  private List<String> remoteCidrs;

  @Column(name = "pre_shared_key", nullable = false)
  @Convert(converter = EncryptedStringConverter.class)
  private String preSharedKey;

  @Column(name = "pre_shared_key_version", nullable = false)
  private int preSharedKeyVersion = 1;

  @Column(nullable = false)
  private String status = "PENDING";

  @Column(name = "connection_state", nullable = false)
  private String connectionState = "UNKNOWN";

  @Column(name = "connection_checked_at")
  private Instant connectionCheckedAt;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  public VpnTunnelEntity() {}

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

  public VpcEntity getVpc() {
    return vpc;
  }

  public void setVpc(VpcEntity vpc) {
    this.vpc = vpc;
  }

  public FloatingIpEntity getFloatingIp() {
    return floatingIp;
  }

  public void setFloatingIp(FloatingIpEntity floatingIp) {
    this.floatingIp = floatingIp;
  }

  public NetworkEdgeNodeEntity getNetworkEdgeNode() {
    return networkEdgeNode;
  }

  public void setNetworkEdgeNode(NetworkEdgeNodeEntity networkEdgeNode) {
    this.networkEdgeNode = networkEdgeNode;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getType() {
    return type;
  }

  public void setType(String type) {
    this.type = type;
  }

  public String getPeerAddress() {
    return peerAddress;
  }

  public void setPeerAddress(String peerAddress) {
    this.peerAddress = peerAddress;
  }

  public String getPeerId() {
    return peerId;
  }

  public void setPeerId(String peerId) {
    this.peerId = peerId;
  }

  public List<String> getRemoteCidrs() {
    return remoteCidrs;
  }

  public void setRemoteCidrs(List<String> remoteCidrs) {
    this.remoteCidrs = remoteCidrs;
  }

  public String getPreSharedKey() {
    return preSharedKey;
  }

  public void setPreSharedKey(String preSharedKey) {
    this.preSharedKey = preSharedKey;
  }

  public int getPreSharedKeyVersion() {
    return preSharedKeyVersion;
  }

  public void setPreSharedKeyVersion(int preSharedKeyVersion) {
    this.preSharedKeyVersion = preSharedKeyVersion;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public String getConnectionState() {
    return connectionState;
  }

  public void setConnectionState(String connectionState) {
    this.connectionState = connectionState;
  }

  public Instant getConnectionCheckedAt() {
    return connectionCheckedAt;
  }

  public void setConnectionCheckedAt(Instant connectionCheckedAt) {
    this.connectionCheckedAt = connectionCheckedAt;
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
}
