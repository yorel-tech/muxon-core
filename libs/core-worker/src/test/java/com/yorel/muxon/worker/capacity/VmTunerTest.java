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
package com.yorel.muxon.worker.capacity;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmToTune;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.VmTuning;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class VmTunerTest {

  private final PlacementStore store = mock(PlacementStore.class);
  private final TenantAwareVmProviderRegistry providers = mock(TenantAwareVmProviderRegistry.class);
  private final VmProvider provider = mock(VmProvider.class);
  private final ExclusiveWork work = ExclusiveWork.withinProcess();
  private final VmTuner tuner = new VmTuner(store, providers, work);
  private final UUID grant = UUID.randomUUID();
  private final UUID node = UUID.randomUUID();

  private VmToTune vm(String externalId, UUID on) {
    return new VmToTune(
        UUID.randomUUID(), "web", externalId, grant, on, null, new VmTuning(4, null));
  }

  private void answers(VmToTune vm, VmOperationResult result) {
    when(provider.tuneVm(vm.id(), vm.externalId(), vm.wanted()))
        .thenReturn(CompletableFuture.completedFuture(result));
  }

  @Test
  void rememberedOnlyWhenItWorked() {
    VmToTune good = vm("101", UUID.randomUUID());
    VmToTune bad = vm("102", node);
    VmToTune sameServer = vm("103", node);
    when(store.vmsToTune()).thenReturn(List.of(bad, sameServer, good));
    when(providers.resolveProviderForTenantDatacenter(grant)).thenReturn(Optional.of(provider));
    answers(good, VmOperationResult.success(null));
    answers(bad, VmOperationResult.failure("no route to host"));

    tuner.run();

    verify(store).tuned(good);
    verify(store, never()).tuned(bad);
    // The next run tries the others on that server again.
    verify(provider, never()).tuneVm(sameServer.id(), "103", sameServer.wanted());
  }

  @Test
  void aProviderThatThrowsDoesNotStopTheRun() {
    VmToTune lost = vm("101", node);
    VmToTune good = vm("102", UUID.randomUUID());
    when(store.vmsToTune()).thenReturn(List.of(lost, good));
    when(providers.resolveProviderForTenantDatacenter(grant)).thenReturn(Optional.of(provider));
    when(provider.tuneVm(lost.id(), "101", lost.wanted()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("gone")));
    answers(good, VmOperationResult.success(null));

    tuner.run();

    verify(store).tuned(good);
    verify(store, never()).tuned(lost);
  }

  @Test
  void oneWorkerAtATime() {
    try (var other = work.tryClaim("vm-tuning").orElseThrow()) {
      tuner.run();
    }
    verifyNoInteractions(store);
    verify(provider, never()).tuneVm(any(), any(), any());
  }
}
