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
package com.yorel.muxon.providers.network;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * SPI for edge data-plane providers (north-south services on a registered edge node).
 *
 * <p>Uses desired-state replace semantics: the control plane sends the complete VPC picture and the
 * provider converges to it. Retried delivery of the same generation MUST NOT duplicate routes,
 * translations, or listeners.
 */
public interface EdgeNetworkProvider {

  /** Unique identifier for this edge provider implementation. */
  String id();

  /** Edge node this instance is bound to. */
  UUID edgeNodeId();

  /**
   * Validate and atomically activate a desired-state generation. Rejects stale generations and
   * returns the applied generation on success.
   */
  CompletableFuture<EdgeApplyResult> applyDesiredState(EdgeDesiredState desired);

  /** Currently active generation for a VPC, or empty when none was ever applied. */
  CompletableFuture<Long> observeGeneration(UUID vpcId);

  /** Live state of every VPN tunnel on this edge node, of all VPCs. */
  default CompletableFuture<List<EdgeTunnelState>> observeTunnels() {
    return CompletableFuture.failedFuture(
        new NetworkProviderException(
            ProviderErrorCategory.UNSUPPORTED,
            "observeTunnels is not supported by edge provider " + id()));
  }

  /** Roll back to the previously applied generation for a VPC. */
  default CompletableFuture<EdgeApplyResult> rollbackToPrevious(UUID vpcId) {
    return CompletableFuture.failedFuture(
        new NetworkProviderException(
            ProviderErrorCategory.UNSUPPORTED,
            "rollbackToPrevious is not supported by edge provider " + id()));
  }
}
