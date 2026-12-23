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

/**
 * Usage of one storage pool as seen from one node.
 *
 * @param key identifies the pool; a shared pool has the same key on every node that mounts it
 * @param shared whether other nodes see the same pool, so that it is counted once per cluster
 */
public record StorageUsage(String key, boolean shared, long totalBytes, long usedBytes) {}
