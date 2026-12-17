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

import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;

/** Chooses the VM entity event after provider create and firewall verification. */
public final class VmFirewallActivation {

  public static final String FAILURE_CODE = "FIREWALL_POLICY_FAILED";

  private VmFirewallActivation() {}

  /**
   * A failed policy apply selects {@code VM_CREATION_FAILED}. The VM is not reported active. A null
   * error means the policy was verified or no security group was attached.
   */
  public static String eventType(RuntimeException policyError) {
    return policyError == null ? EntityEventTypes.VM_CREATED : EntityEventTypes.VM_CREATION_FAILED;
  }
}
