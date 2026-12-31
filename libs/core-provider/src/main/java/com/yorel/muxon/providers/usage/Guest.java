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

import java.util.List;

/**
 * A VM or container on a node, whoever created it, with its configured size.
 *
 * @param id what the hypervisor calls it, which is the external ID of a VM that Muxon manages
 * @param devices what is passed through to it, or null when that was not read
 */
public record Guest(String id, String name, int cpus, long memoryMb, List<DeviceUse> devices) {}
