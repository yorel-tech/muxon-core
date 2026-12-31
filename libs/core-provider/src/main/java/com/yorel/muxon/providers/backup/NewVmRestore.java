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
import java.util.Set;
import java.util.UUID;

/**
 * A backup to restore as a new VM.
 *
 * @param vmId Muxon's ID of the new VM
 * @param node where the VM is created
 * @param diskStorage where its disks go, or null for the storages named in the backup
 * @param nics the network cards that replace those in the backup, in order
 * @param heldNumbers VM numbers that must not be used
 */
public record NewVmRestore(
    UUID vmId,
    String name,
    String node,
    String volume,
    String diskStorage,
    List<String> nics,
    Set<Integer> heldNumbers) {}
