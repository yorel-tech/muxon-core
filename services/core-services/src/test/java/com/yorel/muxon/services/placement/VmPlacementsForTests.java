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
package com.yorel.muxon.services.placement;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.services.capacity.GuaranteeEdition;
import org.springframework.beans.factory.ObjectProvider;

public final class VmPlacementsForTests {

  private VmPlacementsForTests() {}

  /**
   * @param policy null for Core without the enterprise edition
   */
  @SuppressWarnings("unchecked")
  public static VmPlacement with(
      PlacementPolicy policy, PlacementStore store, AuthorizationService authorization) {
    ObjectProvider<PlacementPolicy> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(policy);
    return new VmPlacement(provider, store, authorization);
  }

  /** Lets VMs have a guarantee of their own, as the enterprise edition does. */
  @SuppressWarnings("unchecked")
  public static VmPlacement withGuarantees(PlacementStore store) {
    ObjectProvider<GuaranteeEdition> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(new GuaranteeEdition() {});
    VmPlacement placement = with(null, store, null);
    placement.setGuarantees(provider);
    return placement;
  }
}
