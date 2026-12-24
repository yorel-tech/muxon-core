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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class VmDiskSizeTest {

  @Test
  void readsEveryDiskAndFillsInMissingSizes() {
    assertEquals(
        List.of(51200L, 7L, 1024L),
        VmDiskSize.diskSizesMb(
            "{\"storage\":{\"disks\":[{\"sizeMb\":51200},{},{\"sizeMb\":1024}]}}", 7));
  }

  @Test
  void vmWithoutListedDisksHasOne() {
    assertEquals(List.of(7L), VmDiskSize.diskSizesMb("{\"storage\":{\"disks\":[]}}", 7));
    assertEquals(List.of(7L), VmDiskSize.diskSizesMb(null, 7));
  }

  @Test
  void refusesMoreDisksThanAVmCanHave() {
    assertEquals(31, VmDiskSize.diskSizesMb(specWithDisks(31), 7).size());
    assertThrows(
        IllegalArgumentException.class, () -> VmDiskSize.diskSizesMb(specWithDisks(32), 7));
  }

  private static String specWithDisks(int count) {
    return "{\"storage\":{\"disks\":["
        + String.join(",", Collections.nCopies(count, "{\"sizeMb\":1024}"))
        + "]}}";
  }
}
