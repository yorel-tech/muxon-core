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
package com.yorel.muxon.providers;

import java.util.UUID;

/**
 * How a move ended.
 *
 * @param nodeId where the hypervisor says the VM is now, or null when it cannot say. This also
 *     counts when the move failed.
 * @param error why it failed, or null
 */
public record VmMoveResult(Outcome outcome, UUID nodeId, String error) {

  public enum Outcome {
    MOVED,
    CANCELLED,
    FAILED
  }

  public static VmMoveResult moved(UUID nodeId) {
    return new VmMoveResult(Outcome.MOVED, nodeId, null);
  }

  public static VmMoveResult cancelled(UUID nodeId) {
    return new VmMoveResult(Outcome.CANCELLED, nodeId, null);
  }

  public static VmMoveResult failed(UUID nodeId, String error) {
    return new VmMoveResult(Outcome.FAILED, nodeId, error);
  }
}
