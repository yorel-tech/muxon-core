/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import org.junit.jupiter.api.Test;

class VmFirewallActivationTest {

  @Test
  void applyFailurePublishesCreationFailed() {
    assertEquals(
        EntityEventTypes.VM_CREATION_FAILED,
        VmFirewallActivation.eventType(new IllegalStateException("firewall group was not created")));
    assertEquals(EntityEventTypes.VM_CREATED, VmFirewallActivation.eventType(null));
    assertEquals("FIREWALL_POLICY_FAILED", VmFirewallActivation.FAILURE_CODE);
  }
}
