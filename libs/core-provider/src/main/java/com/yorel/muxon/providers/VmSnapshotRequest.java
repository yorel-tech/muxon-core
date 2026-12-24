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
 * A snapshot operation on a VM.
 *
 * @param snapshotName name of the snapshot on the hypervisor
 */
public record VmSnapshotRequest(
    UUID vmId,
    String externalVmId,
    String snapshotName,
    String description,
    boolean includeMemory,
    String correlationId) {

  /** The hypervisor name of a snapshot: a letter first, and within Proxmox's 40 characters. */
  public static String hypervisorName(UUID snapshotId) {
    return "mx" + snapshotId.toString().replace("-", "");
  }
}
