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
package com.yorel.muxon.db.placement;

import com.yorel.muxon.providers.usage.NodeDevices;
import java.util.List;
import java.util.UUID;

/**
 * What is known about a node.
 *
 * @param memoryMb 0 when unknown
 * @param cpus 0 when unknown
 * @param storages null when unknown
 * @param otherGuests guests that Muxon does not manage, with their configured size
 */
public record NodeState(
    UUID id,
    String name,
    boolean ready,
    long memoryMb,
    int cpus,
    String cpuVendor,
    List<String> cpuFlags,
    List<String> storages,
    List<NodeDevices> devices,
    int otherGuests,
    int otherVcpus,
    long otherMemoryMb) {}
