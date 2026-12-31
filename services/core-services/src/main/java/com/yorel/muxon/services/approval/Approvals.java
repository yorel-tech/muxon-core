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
package com.yorel.muxon.services.approval;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Asks the edition's {@link ApprovalGate}, if there is one.
 *
 * <p>Everything that creates a VM or makes one larger must call this. {@code
 * QuotaCallersAreGovernedTest} finds a new path that does not.
 */
@Component
public class Approvals {

  /** Admits everything. */
  public static final Approvals NONE = new Approvals(null);

  /** Asked on every call, because the gate itself uses services that use this class. */
  private final ObjectProvider<ApprovalGate> gate;

  public Approvals(ObjectProvider<ApprovalGate> gate) {
    this.gate = gate;
  }

  public void admit(GovernedChange change) {
    ApprovalGate active = gate == null ? null : gate.getIfAvailable();
    if (active != null) {
      active.admit(change);
    }
  }
}
