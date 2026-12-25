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

import com.yorel.muxon.providers.network.EdgeApplyResult;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeNetworkProvider;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/** Edge data plane served by a {@code muxon-edge-agent}. Each call uses its own connection. */
public final class EdgeAgentNetworkProvider implements EdgeNetworkProvider {

  private final UUID edgeNodeId;
  private final Supplier<EdgeAgentClient> connections;

  EdgeAgentNetworkProvider(UUID edgeNodeId, Supplier<EdgeAgentClient> connections) {
    this.edgeNodeId = edgeNodeId;
    this.connections = connections;
  }

  @Override
  public String id() {
    return "muxon-edge-agent";
  }

  @Override
  public UUID edgeNodeId() {
    return edgeNodeId;
  }

  @Override
  public CompletableFuture<EdgeApplyResult> applyDesiredState(EdgeDesiredState desired) {
    return call(client -> EdgeJson.result(client.apply(EdgeJson.stateJson(desired))));
  }

  @Override
  public CompletableFuture<Long> observeGeneration(UUID vpcId) {
    return call(client -> client.observe(vpcId));
  }

  @Override
  public CompletableFuture<List<EdgeTunnelState>> observeTunnels() {
    return call(client -> EdgeJson.tunnels(client.observeTunnels()));
  }

  @Override
  public CompletableFuture<EdgeApplyResult> rollbackToPrevious(UUID vpcId) {
    return call(client -> EdgeJson.result(client.rollback(vpcId)));
  }

  private <T> CompletableFuture<T> call(Function<EdgeAgentClient, T> body) {
    try (EdgeAgentClient client = connections.get()) {
      return CompletableFuture.completedFuture(body.apply(client));
    } catch (StatusRuntimeException e) {
      return CompletableFuture.failedFuture(translate(e));
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private static NetworkProviderException translate(StatusRuntimeException error) {
    Status status = error.getStatus();
    ProviderErrorCategory category =
        switch (status.getCode()) {
          case PERMISSION_DENIED, UNAUTHENTICATED -> ProviderErrorCategory.PERMISSION_DENIED;
          case FAILED_PRECONDITION, INVALID_ARGUMENT -> ProviderErrorCategory.INVALID_CONFIGURATION;
          case DEADLINE_EXCEEDED -> ProviderErrorCategory.TIMEOUT_UNKNOWN;
          case UNIMPLEMENTED -> ProviderErrorCategory.UNSUPPORTED;
          case UNAVAILABLE -> ProviderErrorCategory.UNAVAILABLE;
          default -> ProviderErrorCategory.PROVIDER_TASK_FAILED;
        };
    String detail =
        status.getDescription() == null ? status.getCode().name() : status.getDescription();
    return new NetworkProviderException(category, "edge agent: " + detail);
  }
}
