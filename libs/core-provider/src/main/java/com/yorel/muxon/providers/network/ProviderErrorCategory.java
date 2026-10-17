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

/** Stable failure categories for network-provider operations (retry decision + redaction). */
public enum ProviderErrorCategory {
  /** Invalid desired state (bad CIDR, VLAN, MTU, unknown mode): fix config, do not blind-retry. */
  INVALID_CONFIGURATION,
  /** Name/handle collision with an unowned or mismatched resource: operator must resolve. */
  CONFLICT,
  /** Missing credentials or insufficient Proxmox privileges. */
  PERMISSION_DENIED,
  /** Proxmox task failed or API returned 5xx: safe to retry with backoff. */
  PROVIDER_TASK_FAILED,
  /** Proxmox task lost or timed out: outcome unknown, adopt-or-repair on retry. */
  TIMEOUT_UNKNOWN,
  /** Provider unreachable or edge agent down: retry later. */
  UNAVAILABLE,
  /** Requested capability (EVPN, HA, IPv6) is not supported by this provider build. */
  UNSUPPORTED
}
