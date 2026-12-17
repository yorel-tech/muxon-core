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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import org.junit.jupiter.api.Test;

class VmFirewallActivationTest {

  @Test
  void applyFailurePublishesCreationFailed() {
    assertEquals(
        EntityEventTypes.VM_CREATION_FAILED,
        VmFirewallActivation.eventType(
            new IllegalStateException("firewall group was not created")));
    assertEquals(EntityEventTypes.VM_CREATED, VmFirewallActivation.eventType(null));
    assertEquals("FIREWALL_POLICY_FAILED", VmFirewallActivation.FAILURE_CODE);
  }
}
