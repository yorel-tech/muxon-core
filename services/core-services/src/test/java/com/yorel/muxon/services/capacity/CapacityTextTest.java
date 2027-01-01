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
package com.yorel.muxon.services.capacity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class CapacityTextTest {

  @Test
  void neverPromisesMoreThanThereIs() {
    assertEquals("40 GB of memory", CapacityText.memory(40 * 1024));
    assertEquals("0.99 GB of memory", CapacityText.memory(1023));
    assertEquals("0 GB of memory", CapacityText.memory(-5));
    assertEquals("1 GB of memory", CapacityText.missingMemory(1023));
  }

  @Test
  void countsCpus() {
    assertEquals("1 CPU", CapacityText.cpus(1));
    assertEquals("2.5 CPUs", CapacityText.cpus(2.5));
    assertEquals("0.3 CPUs", CapacityText.cpus(0.1 + 0.2));
    assertEquals("0 CPUs", CapacityText.cpus(-1));
  }
}
