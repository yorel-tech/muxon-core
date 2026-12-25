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
package com.yorel.muxon.scale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ScaleSettingsTest {

  @Test
  void defaultsAreTheV1Target() {
    ScaleSettings settings = ScaleSettings.from(Map.of());

    assertEquals(100, settings.tenants());
    assertEquals(2000, settings.vms());
    assertEquals(20, settings.vmsOfTenant(99));
  }

  @Test
  void everyVmGoesToSomeTenant() {
    ScaleSettings settings =
        ScaleSettings.from(Map.of("MUXON_SCALE_TENANTS", "3", "MUXON_SCALE_VMS", "11"));

    assertEquals(11, IntStream.range(0, 3).map(settings::vmsOfTenant).sum());
    assertEquals(4, settings.vmsOfTenant(0));
    assertEquals(3, settings.vmsOfTenant(2));
  }

  @Test
  void aSizeBelowOneIsRefused() {
    Map<String, String> none = Map.of("MUXON_SCALE_TENANTS", "0");

    assertThrows(IllegalArgumentException.class, () -> ScaleSettings.from(none));
  }
}
