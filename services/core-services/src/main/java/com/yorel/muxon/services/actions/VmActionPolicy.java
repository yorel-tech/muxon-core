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

import com.yorel.muxon.api.model.VmAction;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Closes some actions on some VMs, whatever the role of the caller allows. Core closes none. An
 * edition with such rules provides a bean of this type.
 */
public interface VmActionPolicy {

  /** What is closed to the current caller. A VM without a closed action may be left out. */
  Map<UUID, Set<VmAction>> closedActions(Collection<UUID> vmIds);

  /**
   * Called before the current caller changes a VM. There is no caller when Muxon acts on its own,
   * for example when a lease ends.
   *
   * @throws VmActionClosedException if the action is closed to the caller
   */
  void check(UUID vmId, VmAction action);
}
