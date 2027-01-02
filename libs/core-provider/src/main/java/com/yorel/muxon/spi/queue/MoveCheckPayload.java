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

import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** What {@link ProviderQueueCommands#MOVE_CHECK} asks and answers. */
public final class MoveCheckPayload {

  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private MoveCheckPayload() {}

  /**
   * @param nodeId the node it is on, which is no target
   */
  public record MovingVm(UUID id, String externalId, UUID nodeId) {}

  public record Question(List<MovingVm> vms, List<VmMoveNode> nodes) {

    public Map<String, Object> toPayload() {
      return JSON.convertValue(this, MAP);
    }

    public static Question of(Map<String, Object> payload) {
      return JSON.convertValue(payload, Question.class);
    }
  }

  /** The answers by VM. */
  public record Answer(Map<UUID, VmMoveCheck> checks) {

    public Map<String, Object> toPayload() {
      return JSON.convertValue(this, MAP);
    }

    public static Answer of(Map<String, Object> payload) {
      return JSON.convertValue(payload, Answer.class);
    }
  }
}
