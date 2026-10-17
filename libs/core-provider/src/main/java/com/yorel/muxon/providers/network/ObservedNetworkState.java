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

import java.time.Instant;
import java.util.Map;

/** Provider-observed state for a provisioned segment, used by reconciliation and drift reports. */
public record ObservedNetworkState(
    String providerHandle,
    boolean exists,
    boolean converged,
    String observedFingerprint,
    Map<String, String> observedAttributes,
    Instant observedAt) {

  public ObservedNetworkState {
    observedAttributes =
        observedAttributes == null ? Map.of() : Map.copyOf(observedAttributes);
  }

  public static ObservedNetworkState missing(String providerHandle) {
    return new ObservedNetworkState(
        providerHandle, false, false, null, Map.of(), Instant.now());
  }
}
