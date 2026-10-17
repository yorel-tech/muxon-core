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

import java.util.List;

/**
 * Operator-facing readiness verdict for one fabric network.
 *
 * <p>Plain records (Jackson-serializable, no secrets by construction): {@code usable} is false
 * whenever {@code errors} is non-empty; {@code warnings} never block provisioning but call out
 * non-production topologies and unverifiable capabilities.
 */
public record ProxmoxReadinessReport(
    boolean usable, List<String> errors, List<String> warnings, List<NodeReadiness> nodes) {

  public ProxmoxReadinessReport {
    errors = errors == null ? List.of() : List.copyOf(errors);
    warnings = warnings == null ? List.of() : List.copyOf(warnings);
    nodes = nodes == null ? List.of() : List.copyOf(nodes);
  }

  /** Per-node verdict: whether the node was checked, usable, and why not. */
  public record NodeReadiness(String node, boolean checked, boolean present, String detail) {}

  public static ProxmoxReadinessReport ok(
      List<String> warnings, List<NodeReadiness> nodes) {
    return new ProxmoxReadinessReport(true, List.of(), warnings, nodes);
  }

  public static ProxmoxReadinessReport failed(
      List<String> errors, List<String> warnings, List<NodeReadiness> nodes) {
    return new ProxmoxReadinessReport(false, errors, warnings, nodes);
  }

  /** Fail-closed report for transport/auth failures that prevented any evaluation. */
  public static ProxmoxReadinessReport transportFailure(String redactedError) {
    return new ProxmoxReadinessReport(false, List.of(redactedError), List.of(), List.of());
  }
}
