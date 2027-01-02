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

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the hypervisor has against moving a VM. The texts are for administrators.
 *
 * @param running whether the VM runs or is paused
 * @param obstacles against any move of the VM as it is now
 * @param obstaclesWhenStopped against any move once the VM is stopped
 * @param obstaclesByNode against each target, for those that have any
 * @param localDiskBytes how much disk a move has to copy
 */
public record VmMoveCheck(
    boolean running,
    List<String> obstacles,
    List<String> obstaclesWhenStopped,
    Map<UUID, List<String>> obstaclesByNode,
    long localDiskBytes) {

  /** When the hypervisor could not say. */
  public static VmMoveCheck impossible(String reason) {
    return new VmMoveCheck(false, List.of(reason), List.of(reason), Map.of(), 0);
  }
}
