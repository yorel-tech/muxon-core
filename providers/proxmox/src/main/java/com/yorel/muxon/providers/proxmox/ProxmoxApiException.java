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
package com.yorel.muxon.providers.proxmox;

/**
 * Typed failure for Proxmox VE REST calls.
 *
 * <p>Messages are built exclusively from redacted response snippets, so ticket values, CSRF tokens,
 * API-token secrets, and passwords can never leak into logs or persisted {@code network_operation}
 * rows. The original secret-bearing payload is never retained.
 */
public final class ProxmoxApiException extends RuntimeException {

  /** Machine-readable failure class used for retry and persistence decisions. */
  public enum Kind {
    INVALID_REQUEST,
    AUTHENTICATION,
    FORBIDDEN,
    NOT_FOUND,
    CONFLICT,
    SERVER_ERROR,
    NETWORK,
    TIMEOUT
  }

  private final Kind kind;
  private final int httpStatus;
  private final boolean retryable;

  public ProxmoxApiException(Kind kind, int httpStatus, String redactedMessage) {
    super(redactedMessage);
    this.kind = kind;
    this.httpStatus = httpStatus;
    this.retryable = kind == Kind.SERVER_ERROR || kind == Kind.NETWORK || kind == Kind.TIMEOUT;
  }

  public ProxmoxApiException(Kind kind, int httpStatus, String redactedMessage, Throwable cause) {
    super(redactedMessage, cause);
    this.kind = kind;
    this.httpStatus = httpStatus;
    this.retryable = kind == Kind.SERVER_ERROR || kind == Kind.NETWORK || kind == Kind.TIMEOUT;
  }

  /** Maps an HTTP status to a {@link Kind}; -1 means no HTTP exchange happened. */
  public static ProxmoxApiException forStatus(int status, String redactedDetail, String path) {
    Kind kind =
        switch (status) {
          case 400 -> Kind.INVALID_REQUEST;
          case 401 -> Kind.AUTHENTICATION;
          case 403 -> Kind.FORBIDDEN;
          case 404 -> Kind.NOT_FOUND;
          case 409 -> Kind.CONFLICT;
          default ->
              status >= 500 && !isParameterError(redactedDetail)
                  ? Kind.SERVER_ERROR
                  : Kind.INVALID_REQUEST;
        };
    return new ProxmoxApiException(
        kind, status, "Proxmox API " + status + " for " + path + ": " + redactedDetail);
  }

  /** Proxmox reports a wrong parameter as 500 when it finds it while it holds the SDN lock. */
  private static boolean isParameterError(String detail) {
    return detail != null && detail.contains("Parameter verification failed");
  }

  public static ProxmoxApiException network(String redactedDetail, Throwable cause) {
    return new ProxmoxApiException(
        Kind.NETWORK, -1, "Proxmox API unreachable: " + redactedDetail, cause);
  }

  public static ProxmoxApiException timeout(String path, Throwable cause) {
    return new ProxmoxApiException(Kind.TIMEOUT, -1, "Proxmox API timed out for " + path, cause);
  }

  public Kind kind() {
    return kind;
  }

  /** HTTP status, or -1 when the failure happened before/without an HTTP exchange. */
  public int httpStatus() {
    return httpStatus;
  }

  /** Whether the caller may retry with backoff (server errors, network failures, timeouts). */
  public boolean retryable() {
    return retryable;
  }

  /** Best-effort duplicate detection for idempotent create paths ("already exists"). */
  public boolean isAlreadyExists() {
    String message = getMessage();
    return message != null
        && (message.contains("already exists") || message.contains("already defined"));
  }

  /** Whether the object is absent. The SDN endpoints answer 500 with a text, not 404. */
  public boolean isAbsent() {
    String message = getMessage();
    return kind == Kind.NOT_FOUND || (message != null && message.contains("does not exist"));
  }

  /** Whether another VNet already uses the VXLAN tag, for example after a concurrent create. */
  public boolean isTagInUse() {
    String message = getMessage();
    return message != null && message.contains("already exist in vnet");
  }
}
