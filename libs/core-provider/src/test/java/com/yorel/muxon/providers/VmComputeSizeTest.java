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

import org.junit.jupiter.api.Test;

class VmComputeSizeTest {

  @Test
  void readsTheRequestedSize() {
    assertEquals(
        new VmComputeSize(6, 12288, true),
        VmComputeSize.fromSpec(
            "{\"compute\":{\"cpus\":6,\"memorySizeMb\":12288,\"nestedVirtualization\":true}}"));
    assertEquals(
        new VmComputeSize(1, 512, false),
        VmComputeSize.fromSpec(
            "{\"compute\":{\"cpus\":1,\"memorySizeMb\":512,\"nestedVirtualization\":null}}"));
  }

  @Test
  void specsWithoutASizeGetTheDefault() {
    VmComputeSize fallback = new VmComputeSize(2, 2048, false);
    assertEquals(fallback, VmComputeSize.fromSpec(null));
    assertEquals(fallback, VmComputeSize.fromSpec(""));
    assertEquals(fallback, VmComputeSize.fromSpec("{}"));
    assertEquals(fallback, VmComputeSize.fromSpec("{\"compute\":null}"));
  }

  @Test
  void rejectsUnusableSpecs() {
    assertThrows(IllegalArgumentException.class, () -> VmComputeSize.fromSpec("{oops"));
    assertThrows(
        IllegalArgumentException.class,
        () -> VmComputeSize.fromSpec("{\"compute\":{\"cpus\":0,\"memorySizeMb\":512}}"));
  }
}
