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
package com.yorel.muxon.worker.marks;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmToMark;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class VmMarkerTest {

  private final PlacementStore store = mock(PlacementStore.class);
  private final TenantAwareVmProviderRegistry providers = mock(TenantAwareVmProviderRegistry.class);
  private final VmProvider provider = mock(VmProvider.class);
  private final ExclusiveWork work = ExclusiveWork.withinProcess();
  private final VmMarker marker = new VmMarker(store, providers, work);
  private final UUID grant = UUID.randomUUID();
  private final UUID node = UUID.randomUUID();

  private VmToMark vm(String externalId, UUID on, VmOperationResult answer) {
    VmToMark vm = new VmToMark(UUID.randomUUID(), "web", externalId, grant, on);
    when(provider.markVm(vm.id(), externalId))
        .thenReturn(CompletableFuture.completedFuture(answer));
    return vm;
  }

  @Test
  void eachVmIsMarkedOnceAndAFailureIsNotRepeatedEveryRun() {
    VmToMark bad = vm("101", node, VmOperationResult.failure("no right to change it"));
    VmToMark sameServer = vm("102", node, VmOperationResult.success(null));
    VmToMark good = vm("103", UUID.randomUUID(), VmOperationResult.success(null));
    when(store.vmsToMark(anyInt()))
        .thenReturn(List.of(bad, sameServer, good))
        .thenReturn(List.of(bad, sameServer));
    when(providers.resolveProviderForTenantDatacenter(grant)).thenReturn(Optional.of(provider));

    marker.run();

    verify(store).marked(good.id());
    verify(provider, never()).markVm(sameServer.id(), "102");

    marker.run();

    verify(store).marked(sameServer.id());
    verify(provider, times(1)).markVm(bad.id(), "101");
    verify(store, never()).marked(bad.id());
  }

  @Test
  void oneWorkerAtATime() {
    try (var other = work.tryClaim("vm-marks").orElseThrow()) {
      marker.run();
    }
    verifyNoInteractions(store);
    verify(provider, never()).markVm(any(), any());
  }
}
