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

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Moves a VM to another node.
 *
 * @param fromNodeId where the VM was when the move began
 * @param nodes all nodes of the provider
 * @param deviceAddresses the PCI devices of the VM on the target, where Muxon picks them
 * @param resumed whether an earlier attempt at the same command may have begun the move
 * @param timeout after which the move is stopped
 */
public record VmMoveRequest(
    UUID vmId,
    String externalVmId,
    UUID fromNodeId,
    UUID targetNodeId,
    List<VmMoveNode> nodes,
    List<String> deviceAddresses,
    boolean resumed,
    Duration timeout,
    Watcher watcher) {

  /** Follows a move. It is asked every few seconds. */
  public interface Watcher {
    void progress(int percent);

    /** Whether the move should stop. */
    boolean isCancelled();
  }

  public VmMoveRequest from(UUID nodeId) {
    return new VmMoveRequest(
        vmId,
        externalVmId,
        nodeId,
        targetNodeId,
        nodes,
        deviceAddresses,
        resumed,
        timeout,
        watcher);
  }

  public VmMoveNode target() {
    return nodes.stream()
        .filter(node -> node.id().equals(targetNodeId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("The new server is gone"));
  }
}
