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
package com.yorel.muxon.services.actions;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.db.model.VmEntity;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Asks the edition's {@link VmActionPolicy}, if there is one.
 *
 * <p>Every change to an existing VM must call this, except those in {@code
 * VmChangesAskThePolicyTest}, which finds a new one that does not.
 */
@Component
public class VmActions {

  /** Closes nothing. */
  public static final VmActions NONE = new VmActions(null);

  private final ObjectProvider<VmActionPolicy> policy;

  public VmActions(ObjectProvider<VmActionPolicy> policy) {
    this.policy = policy;
  }

  /**
   * @throws VmActionClosedException if the action is closed to the caller
   */
  public void check(VmEntity vm, VmAction action) {
    VmActionPolicy active = active();
    if (active != null && !(action == VmAction.DELETE && failed(vm.getStatus()))) {
      active.check(vm.getId(), action);
    }
  }

  public Map<UUID, Set<VmAction>> closedActions(Collection<UUID> vmIds) {
    VmActionPolicy active = active();
    return active == null || vmIds.isEmpty() ? Map.of() : active.closedActions(vmIds);
  }

  /** A VM that could not be created can always be deleted. It is no use to anyone. */
  public static boolean failed(VmStatus status) {
    return status == VmStatus.ERROR;
  }

  private VmActionPolicy active() {
    return policy == null ? null : policy.getIfAvailable();
  }
}
