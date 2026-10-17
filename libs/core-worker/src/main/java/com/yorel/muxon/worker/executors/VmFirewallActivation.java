/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

package com.yorel.muxon.worker.executors;

import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;

/** Chooses the VM entity event after provider create and firewall verification. */
public final class VmFirewallActivation {

  public static final String FAILURE_CODE = "FIREWALL_POLICY_FAILED";

  private VmFirewallActivation() {}

  /**
   * A failed policy apply selects {@code VM_CREATION_FAILED}. The VM is not reported active.
   * A null error means the policy was verified or no security group was attached.
   */
  public static String eventType(RuntimeException policyError) {
    return policyError == null
        ? EntityEventTypes.VM_CREATED
        : EntityEventTypes.VM_CREATION_FAILED;
  }
}
