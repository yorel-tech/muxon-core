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

/** Outcome of fabric validation: usable flag plus per-node diagnostics (no secrets). */
public record FabricValidationResult(
    boolean usable, List<String> errors, List<FabricNodeStatus> nodeStatuses) {

  public FabricValidationResult {
    errors = errors == null ? List.of() : List.copyOf(errors);
    nodeStatuses = nodeStatuses == null ? List.of() : List.copyOf(nodeStatuses);
  }

  public static FabricValidationResult ok(List<FabricNodeStatus> nodeStatuses) {
    return new FabricValidationResult(true, List.of(), nodeStatuses);
  }

  public static FabricValidationResult failed(List<String> errors, List<FabricNodeStatus> nodes) {
    return new FabricValidationResult(false, errors, nodes);
  }

  /** Per-node bridge/SDN visibility used by readiness output and error messages. */
  public record FabricNodeStatus(
      String nodeName, boolean present, String detail) {}
}
