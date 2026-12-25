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
package com.yorel.muxon.edge;

import com.yorel.muxon.providers.network.EdgeApplyResult;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import java.util.List;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** JSON body used inside the edge gRPC messages. */
public final class EdgeJson {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private EdgeJson() {}

  public static EdgeDesiredState state(String json) {
    try {
      return MAPPER.readValue(json, EdgeDesiredState.class);
    } catch (RuntimeException e) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "desired state is not valid JSON");
    }
  }

  public static String stateJson(EdgeDesiredState state) {
    return MAPPER.writeValueAsString(state);
  }

  public static String tunnels(List<EdgeTunnelState> tunnels) {
    return MAPPER.writeValueAsString(tunnels);
  }

  public static List<EdgeTunnelState> tunnels(String json) {
    return MAPPER.readValue(json, new TypeReference<List<EdgeTunnelState>>() {});
  }

  public static String result(EdgeApplyResult result) {
    return MAPPER.writeValueAsString(result);
  }

  public static EdgeApplyResult result(String json) {
    return MAPPER.readValue(json, EdgeApplyResult.class);
  }
}
