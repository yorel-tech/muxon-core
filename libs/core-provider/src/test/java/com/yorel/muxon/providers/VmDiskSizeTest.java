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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class VmDiskSizeTest {

  @Test
  void readsTheFirstDiskOrFallsBack() {
    assertEquals(
        51200,
        VmDiskSize.firstDiskMb(
            "{\"storage\":{\"disks\":[{\"sizeMb\":51200},{\"sizeMb\":1024}]}}", 7));
    assertEquals(7, VmDiskSize.firstDiskMb("{\"storage\":{\"disks\":[]}}", 7));
    assertEquals(7, VmDiskSize.firstDiskMb("{\"storage\":{\"disks\":[{}]}}", 7));
    assertEquals(7, VmDiskSize.firstDiskMb(null, 7));
  }
}
