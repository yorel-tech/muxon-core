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
package com.yorel.muxon.worker.executors;

import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.proxmox.ProxmoxApiClient;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Retry classification for provider network operations.
 *
 * <p>Pure function of (failure, attempt): retryable failures (task timeouts, transient API errors,
 * name conflicts from concurrent writers, unknown provider errors) take the re-enqueue path with
 * exponential backoff; terminal failures (invalid topology/config, permission denial, unsupported
 * capabilities, exhausted budget) fail the subnet with an actionable diagnostic. Delay guidance is
 * recorded on the {@code network_operation} row and command metadata — the OSS queue has no
 * delayed-visibility primitive, so backoff is advisory until the reconciliation scheduler honors
 * it.
 */
public final class NetworkRetryPolicy {

  /** Maximum provision/delete attempts per subnet before the budget is exhausted. */
  public static final int MAX_ATTEMPTS = 5;

  /** Base backoff in seconds: {@code min(300, 5 * 2^(attempt-1))}. */
  public static final int MAX_DELAY_SECONDS = 300;

  /** Retry vs terminal decision with persistence-ready fields. */
  public record Decision(
      boolean retryable, int delaySeconds, String category, String redactedMessage) {}

  private NetworkRetryPolicy() {}

  /**
   * Classifies a failure.
   *
   * @param failure the thrown failure (may be wrapped in {@link ExecutionException})
   * @param attempt the 1-based attempt that just failed
   */
  public static Decision classify(Throwable failure, int attempt) {
    Throwable root = unwrap(failure);
    String redacted = ProxmoxApiClient.redact(root.getMessage());
    if (attempt >= MAX_ATTEMPTS) {
      return terminal(
          ProviderErrorCategory.TIMEOUT_UNKNOWN,
          "retry budget exhausted after " + attempt + " attempts; last error: " + redacted);
    }
    if (root instanceof InterruptedException) {
      Thread.currentThread().interrupt();
      return terminal(ProviderErrorCategory.TIMEOUT_UNKNOWN, "operation interrupted: " + redacted);
    }
    if (root instanceof TimeoutException) {
      return retryable(
          attempt, ProviderErrorCategory.TIMEOUT_UNKNOWN, "provider call timed out: " + redacted);
    }
    if (root instanceof ProxmoxApiException api) {
      return classifyApiError(api, attempt);
    }
    if (root instanceof NetworkProviderException provider) {
      if (provider.isRetryable()) {
        return retryable(attempt, provider.getCategory(), provider.getMessage());
      }
      return terminal(provider.getCategory(), provider.getMessage());
    }
    if (root instanceof IllegalArgumentException || root instanceof IllegalStateException) {
      return terminal(
          ProviderErrorCategory.INVALID_CONFIGURATION, "invalid request or state: " + redacted);
    }
    if (root instanceof UnsupportedOperationException) {
      return terminal(ProviderErrorCategory.UNSUPPORTED, "unsupported operation: " + redacted);
    }
    return retryable(attempt, ProviderErrorCategory.UNAVAILABLE, "transient failure: " + redacted);
  }

  private static Decision classifyApiError(ProxmoxApiException api, int attempt) {
    // Belt-and-braces: the exception contract asks throw-sites to pre-redact, but decisions are
    // persisted to network_operation, so sanitize again here (redact is idempotent).
    String redacted = ProxmoxApiClient.redact(api.getMessage());
    return switch (api.kind()) {
      case SERVER_ERROR, NETWORK, TIMEOUT ->
          retryable(
              attempt,
              ProviderErrorCategory.PROVIDER_TASK_FAILED,
              "transient Proxmox error: " + redacted);
      case CONFLICT ->
          retryable(
              attempt,
              ProviderErrorCategory.CONFLICT,
              "provider conflict (concurrent writer?): " + redacted);
      case AUTHENTICATION, FORBIDDEN ->
          terminal(
              ProviderErrorCategory.PERMISSION_DENIED, "credential lacks permission: " + redacted);
      case NOT_FOUND ->
          terminal(
              ProviderErrorCategory.INVALID_CONFIGURATION,
              "referenced provider object is absent: " + redacted);
      case INVALID_REQUEST ->
          terminal(
              ProviderErrorCategory.INVALID_CONFIGURATION, "invalid provider request: " + redacted);
    };
  }

  private static Decision retryable(int attempt, ProviderErrorCategory category, String message) {
    return new Decision(true, delaySeconds(attempt), category.name(), message);
  }

  private static Decision terminal(ProviderErrorCategory category, String message) {
    return new Decision(false, 0, category.name(), message);
  }

  static int delaySeconds(int attempt) {
    long delay = 5L << Math.min(attempt - 1, 6);
    return (int) Math.min(delay, MAX_DELAY_SECONDS);
  }

  private static Throwable unwrap(Throwable failure) {
    Throwable current = failure;
    while (current instanceof ExecutionException && current.getCause() != null) {
      current = current.getCause();
    }
    return current == null ? failure : current;
  }
}
