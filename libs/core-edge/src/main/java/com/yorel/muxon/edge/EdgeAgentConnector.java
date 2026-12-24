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
package com.yorel.muxon.edge;

import com.yorel.muxon.providers.network.EdgeHealthProbe;
import com.yorel.muxon.providers.network.EdgeNetworkProvider;
import com.yorel.muxon.providers.network.EdgeNodeCapabilities;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import java.nio.file.Path;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Opens mutually authenticated connections from the control plane to edge agents.
 *
 * <p>The client certificate and the trust store come from {@code muxon.edge.tls.*}. Without them no
 * agent can be reached, so edge nodes stay inactive and reconciliation reports the missing setting.
 */
@Component
public class EdgeAgentConnector implements EdgeHealthProbe {

  private static final Logger logger = LoggerFactory.getLogger(EdgeAgentConnector.class);
  private static final int PROBE_DEADLINE_SECONDS = 5;

  private final String keystore;
  private final String truststore;
  private final String password;
  private final int deadlineSeconds;

  public EdgeAgentConnector(
      @Value("${muxon.edge.tls.keystore:}") String keystore,
      @Value("${muxon.edge.tls.truststore:}") String truststore,
      @Value("${muxon.edge.tls.password:}") String password,
      @Value("${muxon.edge.deadline-seconds:30}") int deadlineSeconds) {
    this.keystore = keystore;
    this.truststore = truststore;
    this.password = password;
    this.deadlineSeconds = deadlineSeconds;
  }

  public EdgeNetworkProvider provider(UUID edgeNodeId, EdgeNodeCapabilities capabilities) {
    return new EdgeAgentNetworkProvider(
        edgeNodeId,
        () ->
            connect(
                capabilities.managementEndpoint(), capabilities.agentIdentity(), deadlineSeconds));
  }

  @Override
  public boolean reachable(String managementEndpoint, String agentIdentity) {
    try (EdgeAgentClient client =
        connect(managementEndpoint, agentIdentity, PROBE_DEADLINE_SECONDS)) {
      return "SERVING".equals(client.health());
    } catch (RuntimeException e) {
      logger.warn("Edge agent at {} is not reachable: {}", managementEndpoint, e.getMessage());
      return false;
    }
  }

  private EdgeAgentClient connect(String endpoint, String agentIdentity, int deadline) {
    if (keystore.isBlank() || truststore.isBlank()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "muxon.edge.tls.keystore and muxon.edge.tls.truststore are not set, "
              + "so the edge agent cannot be reached");
    }
    if (endpoint == null || agentIdentity == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "edge node needs managementEndpoint and agentIdentity");
    }
    int colon = endpoint.lastIndexOf(':');
    try {
      return new EdgeAgentClient(
          endpoint.substring(0, colon).replace("[", "").replace("]", ""),
          Integer.parseInt(endpoint.substring(colon + 1)),
          agentIdentity,
          EdgeTls.keyManager(Path.of(keystore), password.toCharArray()),
          EdgeTls.trustManager(Path.of(truststore), password.toCharArray()),
          deadline);
    } catch (Exception e) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "cannot open a connection to the edge agent at " + endpoint + ": " + e.getMessage());
    }
  }
}
