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
 * Payload keys on {@link CommandMessage} for {@link NetworkQueueCommands}.
 *
 * <p>Payloads are persisted as JSONB on the queue entry, so only JSON scalar values belong here —
 * never credentials or tokens.
 */
public final class NetworkQueuePayloadKeys {

  private NetworkQueuePayloadKeys() {}

  /** {@link java.util.UUID} of the VPC whose edge generation should be reconciled. */
  public static final String VPC_ID = "vpcId";

  /** {@link java.util.UUID} of the {@code subnet} row (string form). */
  public static final String SUBNET_ID = "subnetId";

  /** {@link java.util.UUID} of the infrastructure provider (string form). */
  public static final String PROVIDER_ID = "providerId";

  /** {@link java.util.UUID} of the fabric network (string form). */
  public static final String FABRIC_NETWORK_ID = "fabricNetworkId";

  /** 1-based attempt number; incremented on every retry re-enqueue. */
  public static final String ATTEMPT = "attempt";

  /** True for a command that comes again by itself, so it is not tried again when it fails. */
  public static final String PERIODIC = "periodic";

  /** {@link java.util.UUID} of the triggering {@code network_operation} row (string form). */
  public static final String OPERATION_ID = "operationId";

  /** Provider handle produced by a successful provision (entity-event payloads). */
  public static final String PROVIDER_HANDLE = "providerHandle";

  /** Redacted failure summary (entity-event payloads). */
  public static final String ERROR_MESSAGE = "message";

  /** Stable failure category, e.g. {@code TIMEOUT_UNKNOWN} (entity-event payloads). */
  public static final String ERROR_CATEGORY = "errorCategory";
}
