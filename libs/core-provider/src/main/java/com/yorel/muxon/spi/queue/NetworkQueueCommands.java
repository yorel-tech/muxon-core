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
package com.yorel.muxon.spi.queue;

/**
 * Queue command types for provider network work ({@code EntityType.SUBNET}).
 *
 * <p>Produced by core-services and consumed by the worker's {@code NetworkTaskExecutor} via {@code
 * TaskRouter}. Subnet provision/delete are implemented; NIC policy, edge reconciliation, and
 * fabric-readiness refresh are vocabulary now, handlers in their groups.
 */
public final class NetworkQueueCommands {

  private NetworkQueueCommands() {}

  /** Realize (or adopt) the provider segment for a PENDING subnet. */
  public static final String SUBNET_PROVISION = "SUBNET_PROVISION_COMMAND";

  /** Remove the provider segment for a DELETING subnet. */
  public static final String SUBNET_DELETE = "SUBNET_DELETE_COMMAND";

  /** Apply security-group enforcement at a VM NIC (handler in the SG group). */
  public static final String NIC_POLICY_APPLY = "NIC_POLICY_APPLY_COMMAND";

  /** Reconcile edge desired state for routes/gateways/FIPs/LB (handler in the edge group). */
  public static final String EDGE_STATE_RECONCILE = "EDGE_STATE_RECONCILE_COMMAND";

  /** Create the managed zone of a provider network, or adjust it to the nodes of the cluster. */
  public static final String FABRIC_PROVISION = "FABRIC_PROVISION_COMMAND";

  /** Delete the managed zone of a provider network, and then the network. */
  public static final String FABRIC_DELETE = "FABRIC_DELETE_COMMAND";

  /** Re-run fabric readiness for a fabric network (handler in the reconciliation group). */
  public static final String FABRIC_READINESS_REFRESH = "FABRIC_READINESS_REFRESH_COMMAND";
}
