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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxEffectiveReadiness.EffectiveReadiness;
import org.junit.jupiter.api.Test;

class ProxmoxEffectiveReadinessTest {

  @Test
  void healthyPrerequisitesKeepConfiguredFlags() {
    EffectiveReadiness readiness =
        ProxmoxEffectiveReadiness.derive(true, true, true, true, true, true);

    assertTrue(readiness.publicIpSupported());
    assertTrue(readiness.vxlanSupported());
    assertTrue(readiness.reasons().isEmpty());
  }

  @Test
  void unconfiguredFlagsStayFalseWithReasons() {
    EffectiveReadiness readiness =
        ProxmoxEffectiveReadiness.derive(false, false, true, true, true, true);

    assertFalse(readiness.publicIpSupported());
    assertFalse(readiness.vxlanSupported());
    assertTrue(readiness.reasons().stream().anyMatch(r -> r.contains("not enabled")));
  }

  @Test
  void edgeOutageKillsPublicIpButNotVxlan() {
    EffectiveReadiness unreachable =
        ProxmoxEffectiveReadiness.derive(true, true, true, true, true, false);
    assertFalse(unreachable.publicIpSupported());
    assertTrue(unreachable.vxlanSupported());
    assertTrue(unreachable.reasons().stream().anyMatch(r -> r.contains("unreachable")));

    EffectiveReadiness missing =
        ProxmoxEffectiveReadiness.derive(true, true, true, true, false, false);
    assertFalse(missing.publicIpSupported());
    assertTrue(missing.reasons().stream().anyMatch(r -> r.contains("no edge node")));
  }

  @Test
  void failedUnderlayKillsVxlanAndPublicIp() {
    EffectiveReadiness readiness =
        ProxmoxEffectiveReadiness.derive(true, true, true, false, true, true);

    assertFalse(readiness.vxlanSupported());
    assertTrue(readiness.publicIpSupported());
    assertTrue(readiness.reasons().stream().anyMatch(r -> r.contains("underlay")));
  }

  @Test
  void unusableFabricKillsBoth() {
    EffectiveReadiness readiness =
        ProxmoxEffectiveReadiness.derive(true, true, false, false, true, true);

    assertFalse(readiness.publicIpSupported());
    assertFalse(readiness.vxlanSupported());
  }
}
