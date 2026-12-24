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
package com.yorel.muxon.providers.usage;

import java.time.Instant;

/**
 * Usage of one VM over one interval. A value the hypervisor did not record is null.
 *
 * @param cpuPercent share of the VM's own CPUs in use, 0-100
 */
public record VmUsageSample(
    Instant time,
    Double cpuPercent,
    Long memoryUsedBytes,
    Long memoryTotalBytes,
    Double networkInBytesPerSecond,
    Double networkOutBytesPerSecond,
    Double diskReadBytesPerSecond,
    Double diskWriteBytesPerSecond) {}
