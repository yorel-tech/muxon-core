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
import java.util.Map;
import java.util.UUID;

/** Input to {@link NetworkProvider#validateFabric}: the fabric to check plus cluster context. */
public record FabricValidationRequest(
    UUID providerId,
    UUID fabricNetworkId,
    String fabricNetworkType,
    String fabricNetworkRole,
    String externalId,
    Map<String, Object> fabricConfig,
    List<String> eligibleNodeNames) {

  public FabricValidationRequest {
    fabricConfig = fabricConfig == null ? Map.of() : Map.copyOf(fabricConfig);
    eligibleNodeNames = eligibleNodeNames == null ? List.of() : List.copyOf(eligibleNodeNames);
  }
}
