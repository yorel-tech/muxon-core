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

import java.util.Map;
import java.util.UUID;

/**
 * A change to the size of an existing VM. A null value and a disk that is not listed stay as they
 * are.
 *
 * @param diskSizesMb new sizes by disk slot, each at least the disk's current size
 */
public record VmResizeRequest(
    UUID vmId,
    String externalVmId,
    Integer cpus,
    Integer memoryMb,
    Map<Integer, Long> diskSizesMb,
    String correlationId) {}
