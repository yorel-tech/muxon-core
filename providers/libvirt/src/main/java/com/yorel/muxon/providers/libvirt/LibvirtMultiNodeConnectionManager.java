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
package com.yorel.muxon.providers.libvirt;

import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.repository.NodeRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LibvirtMultiNodeConnectionManager {

  private static final Logger logger =
      LoggerFactory.getLogger(LibvirtMultiNodeConnectionManager.class);

  private final UUID providerId;
  private final NodeRepository nodeRepository;
  private final Map<UUID, LibvirtConnectionManager> nodeConnections = new ConcurrentHashMap<>();

  public LibvirtMultiNodeConnectionManager(UUID providerId, NodeRepository nodeRepository) {
    this.providerId = providerId;
    this.nodeRepository = nodeRepository;
  }

  public Connect getConnection(UUID nodeId) throws LibvirtException {
    LibvirtConnectionManager connectionManager = getOrCreateConnectionManager(nodeId);
    if (connectionManager == null) {
      throw new RuntimeException("Node not found or invalid: " + nodeId);
    }
    return connectionManager.getConnection();
  }

  /** A connection of the caller's own, which the caller closes. */
  Connect open(UUID nodeId) throws LibvirtException {
    LibvirtConnectionManager connectionManager = getOrCreateConnectionManager(nodeId);
    if (connectionManager == null) {
      throw new IllegalStateException("Node not found or invalid: " + nodeId);
    }
    return connectionManager.open();
  }

  public List<NodeEntity> getActiveNodes() {
    List<NodeEntity> allNodes = nodeRepository.findByProviderId(providerId);
    return allNodes.stream().filter(node -> node.getStatus() == Node.StatusEnum.READY).toList();
  }

  public List<NodeEntity> getAllNodes() {
    return nodeRepository.findByProviderId(providerId);
  }

  public Optional<NodeEntity> getNodeById(UUID nodeId) {
    return nodeRepository.findById(nodeId);
  }

  /**
   * Get any available connection from active nodes. Returns the first active node connection, or
   * null if no active nodes are available.
   *
   * @return libvirt connection or null if no active connections
   */
  public Connect getAnyConnection() {
    List<NodeEntity> activeNodes = getActiveNodes();
    if (activeNodes.isEmpty()) {
      return null;
    }

    // Try the first active node
    NodeEntity firstNode = activeNodes.get(0);
    try {
      return getConnection(firstNode.getId());
    } catch (LibvirtException e) {
      logger.warn("Failed to get connection for node {}: {}", firstNode.getId(), e.getMessage());
      return null;
    }
  }

  public boolean testConnection(UUID nodeId) {
    LibvirtConnectionManager connectionManager = getOrCreateConnectionManager(nodeId);
    if (connectionManager == null) {
      return false;
    }
    return connectionManager.testConnection();
  }

  public void closeAll() {
    logger.info("Closing all node connections for provider {}", providerId);
    for (Map.Entry<UUID, LibvirtConnectionManager> entry : nodeConnections.entrySet()) {
      try {
        entry.getValue().closeAll();
      } catch (Exception e) {
        logger.error("Error closing connections for node {}: {}", entry.getKey(), e.getMessage());
      }
    }
    nodeConnections.clear();
  }

  public void closeNode(UUID nodeId) {
    LibvirtConnectionManager connectionManager = nodeConnections.remove(nodeId);
    if (connectionManager != null) {
      connectionManager.closeAll();
      logger.info("Closed connections for node {}", nodeId);
    }
  }

  private LibvirtConnectionManager getOrCreateConnectionManager(UUID nodeId) {
    return nodeConnections.computeIfAbsent(
        nodeId,
        id -> {
          Optional<NodeEntity> nodeOpt = nodeRepository.findById(id);
          if (nodeOpt.isEmpty()) {
            logger.warn("Node {} not found in database", id);
            return null;
          }

          NodeEntity node = nodeOpt.get();
          if (!node.getProvider().getId().equals(providerId)) {
            logger.warn("Node {} does not belong to provider {}", id, providerId);
            return null;
          }

          String uri = buildLibvirtUriFromNode(node);
          Map<String, String> credentials =
              node.getCredentials() != null ? node.getCredentials() : Map.of();

          logger.debug("Creating connection manager for node {} with URI {}", id, uri);
          return new LibvirtConnectionManager(uri, credentials);
        });
  }

  private String buildLibvirtUriFromNode(NodeEntity node) {
    try {
      Map<String, String> credentials = node.getCredentials();
      if (credentials == null) {
        throw new IllegalArgumentException("Node credentials are required");
      }

      String uri = credentials.get("uri");
      if (uri != null && !uri.isBlank()) {
        logger.debug("Using explicit Libvirt URI for node {}: {}", node.getId(), uri);
        return uri.trim();
      }

      String host = credentials.get("host");
      String user = credentials.get("user");
      if (host == null || user == null) {
        throw new IllegalArgumentException(
            "Node credentials must contain either 'uri' (e.g. qemu:///system) or both 'host' and 'user' for SSH");
      }

      String sshUri = String.format("qemu+ssh://%s@%s/system", user, host);
      logger.debug("Built SSH Libvirt URI for node {}: {}", node.getId(), sshUri);
      return sshUri;
    } catch (Exception e) {
      logger.error(
          "Failed to build Libvirt URI from node credentials for node {}: {}",
          node.getId(),
          e.getMessage(),
          e);
      throw new RuntimeException("Invalid node credentials for Libvirt connection", e);
    }
  }
}
