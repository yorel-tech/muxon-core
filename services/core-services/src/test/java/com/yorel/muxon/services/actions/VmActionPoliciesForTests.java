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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.VmAction;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;

/** Stands in for the rules of an edition. */
public final class VmActionPoliciesForTests {

  private VmActionPoliciesForTests() {}

  /** Closes these actions on this VM. */
  public static VmActions closing(UUID vmId, VmAction... actions) {
    Set<VmAction> closed = Set.of(actions);
    return with(
        new VmActionPolicy() {
          @Override
          public Map<UUID, Set<VmAction>> closedActions(Collection<UUID> vmIds) {
            return Map.of(vmId, closed);
          }

          @Override
          public void check(UUID id, VmAction action) {
            if (id.equals(vmId) && closed.contains(action)) {
              throw new VmActionClosedException("closed: " + action);
            }
          }
        });
  }

  @SuppressWarnings("unchecked")
  public static VmActions with(VmActionPolicy policy) {
    ObjectProvider<VmActionPolicy> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(policy);
    return new VmActions(provider);
  }
}
