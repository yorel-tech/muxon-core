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
package com.yorel.muxon.db.moves;

import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A move of a VM to another node.
 *
 * @param toNodeId the chosen node, or null while none is
 * @param wantedNodeId the node that somebody asked for, or null
 * @param whenStopped whether it waited, or waits, until the VM is stopped
 * @param devices those held on the new node
 * @param reason why it was asked for
 * @param error why it failed
 */
public record VmMove(
    UUID id,
    UUID vmId,
    UUID datacenterId,
    UUID fromNodeId,
    UUID toNodeId,
    UUID wantedNodeId,
    Cause cause,
    State state,
    boolean whenStopped,
    boolean cancelRequested,
    List<HeldDevice> devices,
    Long localDiskBytes,
    String reason,
    String error,
    UUID requestedBy,
    UUID jobId,
    Instant createdAt,
    Instant startedAt,
    Instant endedAt) {

  /** Who wanted the move. */
  public enum Cause {
    /** An administrator. */
    ADMIN,
    /** Somebody at the hypervisor. Muxon only noticed it. */
    OUTSIDE
  }

  public enum State {
    SUGGESTED,
    WAITING,
    RUNNING,
    DONE,
    FAILED,
    CANCELLED
  }
}
