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
import java.util.List;
import java.util.UUID;

/**
 * Desired-state apply for one edge appliance.
 *
 * <p>Untrusted callers and stale generations return before nftables or routing commands run.
 * Repeating the active generation is a no-op. Rollback re-installs the previous generation.
 */
public final class EdgeAgentService {

  private final EdgeIdentityGate identities;
  private final GenerationStore store;
  private final NftablesApplicator nftables;
  private final DataplaneApplicator dataplane;
  private final IpvsApplicator ipvs;

  public EdgeAgentService(
      EdgeIdentityGate identities,
      GenerationStore store,
      NftablesApplicator nftables,
      DataplaneApplicator dataplane,
      IpvsApplicator ipvs) {
    this.identities = identities;
    this.store = store;
    this.nftables = nftables;
    this.dataplane = dataplane;
    this.ipvs = ipvs;
  }

  public String health(String commonName) {
    identities.requireTrusted(commonName);
    return "SERVING";
  }

  public void validate(String commonName, EdgeDesiredState state) {
    identities.requireTrusted(commonName);
    requireShape(state);
    String script = NftablesRenderer.render(List.of(state));
    nftables.check(script);
  }

  public EdgeApplyResult apply(String commonName, EdgeDesiredState state) {
    identities.requireTrusted(commonName);
    requireShape(state);
    long current = store.generation(state.vpcId());
    if (state.generation() < current) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.STALE_GENERATION,
          "generation " + state.generation() + " is older than active generation " + current);
    }
    if (state.generation() == current) {
      return new EdgeApplyResult(
          state.vpcId(), state.edgeNodeId(), current, false, "generation already active");
    }
    List<EdgeDesiredState> snapshot = store.preview(state);
    install(snapshot, state);
    store.commit(state);
    return new EdgeApplyResult(
        state.vpcId(), state.edgeNodeId(), state.generation(), true, "applied");
  }

  public long observe(String commonName, UUID vpcId) {
    identities.requireTrusted(commonName);
    if (vpcId == null) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "vpcId is required");
    }
    return store.generation(vpcId);
  }

  public EdgeApplyResult rollback(String commonName, UUID vpcId) {
    identities.requireTrusted(commonName);
    EdgeDesiredState restored = store.previous(vpcId);
    if (restored == null) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "no previous generation for " + vpcId);
    }
    install(store.preview(restored), restored);
    store.commitRollback(vpcId);
    return new EdgeApplyResult(
        vpcId, restored.edgeNodeId(), restored.generation(), true, "rolled back");
  }

  private void install(List<EdgeDesiredState> snapshot, EdgeDesiredState changed) {
    String script = NftablesRenderer.render(snapshot);
    nftables.check(script);
    dataplane.apply(DataplaneRenderer.render(changed));
    nftables.apply(script);
    ipvs.apply(IpvsRenderer.render(snapshot));
  }

  private static void requireShape(EdgeDesiredState state) {
    if (state == null || state.vpcId() == null || state.edgeNodeId() == null) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "desired state requires vpcId and edgeNodeId");
    }
    if (state.generation() < 1) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "generation must be >= 1");
    }
    if (state.digest() != null && !state.digest().equals(EdgeDesiredState.computeDigest(state))) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "desired-state digest does not match content");
    }
    for (EdgeDesiredState.EdgeSubnetAttachment subnet : state.subnets()) {
      if (subnet.subnetId() == null || subnet.cidr() == null || subnet.gatewayIp() == null) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "subnet attachment is incomplete");
      }
    }
  }
}
