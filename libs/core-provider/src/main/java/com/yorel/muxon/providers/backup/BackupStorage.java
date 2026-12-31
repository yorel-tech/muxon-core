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
package com.yorel.muxon.providers.backup;

import java.util.List;

/**
 * A storage that can hold backups.
 *
 * @param type for example {@code nfs} or {@code pbs}
 * @param location where the storage keeps its backups, the same for two storages that share them;
 *     null when it is on the node itself
 * @param shared whether the nodes see the same backups there
 * @param missingNodes the nodes that cannot use it now
 * @param freeBytes null when it is not known
 */
public record BackupStorage(
    String name,
    String type,
    String location,
    boolean shared,
    List<String> missingNodes,
    Long totalBytes,
    Long freeBytes) {

  /** Whether it is a Proxmox Backup Server, which can manage retention itself. */
  public boolean isBackupServer() {
    return "pbs".equals(type);
  }
}
