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

/**
 * Typed failure for network/edge provider operations.
 *
 * <p>Carries a stable {@link ProviderErrorCategory}, retryability, the provider task id (Proxmox
 * UPID or edge generation) when available, and the affected resource. Messages MUST be redacted —
 * never include API tokens, tickets, or private keys.
 */
public class NetworkProviderException extends RuntimeException {

  private final ProviderErrorCategory category;
  private final boolean retryable;
  private final String providerTaskId;
  private final String resourceRef;

  public NetworkProviderException(
      ProviderErrorCategory category,
      boolean retryable,
      String providerTaskId,
      String resourceRef,
      String message) {
    super(message);
    this.category = category;
    this.retryable = retryable;
    this.providerTaskId = providerTaskId;
    this.resourceRef = resourceRef;
  }

  public NetworkProviderException(ProviderErrorCategory category, String message) {
    this(category, defaultRetryable(category), null, null, message);
  }

  private static boolean defaultRetryable(ProviderErrorCategory category) {
    return switch (category) {
      case PROVIDER_TASK_FAILED, TIMEOUT_UNKNOWN, UNAVAILABLE -> true;
      case INVALID_CONFIGURATION, CONFLICT, PERMISSION_DENIED, UNSUPPORTED -> false;
    };
  }

  public ProviderErrorCategory getCategory() {
    return category;
  }

  public boolean isRetryable() {
    return retryable;
  }

  public String getProviderTaskId() {
    return providerTaskId;
  }

  public String getResourceRef() {
    return resourceRef;
  }
}
