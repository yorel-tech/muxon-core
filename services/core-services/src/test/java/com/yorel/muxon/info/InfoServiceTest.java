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
package com.yorel.muxon.info;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yorel.muxon.api.dto.InfoResponse;
import com.yorel.muxon.api.dto.LicenseView;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InfoServiceTest {

  private static InfoResponse info(LicenseViewProvider license) {
    CoreCapabilityProvider core = new CoreCapabilityProvider("");
    return new InfoService(
            new CapabilityRegistry(List.of(core)),
            new ModuleRegistry(List.of(core)),
            license,
            "CORE",
            "Muxon",
            "1")
        .getInfo();
  }

  @Test
  void coreNeedsNoLicenseAndAdvertisesOnlyWhatExists() {
    InfoResponse info = info(new CoreLicenseViewProvider());

    assertEquals("core", info.getLicense().getType());
    assertNull(info.getLicense().getExpires());
    assertEquals(
        List.of("compute.device_types", "compute.placement_groups", "monitoring.metrics"),
        info.getCapabilities());
  }

  @Test
  void anotherEditionCanReplaceTheLicense() {
    LicenseView other = new LicenseView("enterprise", null, Map.of());
    assertEquals(other, info(() -> other).getLicense());
  }
}
