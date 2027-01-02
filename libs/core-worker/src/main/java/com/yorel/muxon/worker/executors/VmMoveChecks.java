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

import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveCheckRequest;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.MoveCheckPayload.Answer;
import com.yorel.muxon.spi.queue.MoveCheckPayload.MovingVm;
import com.yorel.muxon.spi.queue.MoveCheckPayload.Question;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.stereotype.Component;

/** Asks a hypervisor what keeps VMs from moving, for an API call that waits for the answer. */
@Component
class VmMoveChecks {

  private static final int AT_ONCE = 8;

  private final TenantAwareVmProviderRegistry providers;

  VmMoveChecks(TenantAwareVmProviderRegistry providers) {
    this.providers = providers;
  }

  Map<String, Object> answer(CommandMessage command) {
    Question question = Question.of(command.payload());
    VmProvider provider =
        providers
            .getProviderById(command.entityId().toString())
            .orElseThrow(() -> new IllegalStateException("Provider not found"));
    Map<UUID, Future<VmMoveCheck>> pending = new HashMap<>();
    Map<UUID, VmMoveCheck> checks = new HashMap<>();
    try (ExecutorService threads = Executors.newFixedThreadPool(AT_ONCE)) {
      for (MovingVm vm : question.vms()) {
        pending.put(vm.id(), threads.submit(() -> check(provider, question, vm)));
      }
    }
    pending.forEach((vm, check) -> checks.put(vm, check.resultNow()));
    return new Answer(checks).toPayload();
  }

  private static VmMoveCheck check(VmProvider provider, Question question, MovingVm vm) {
    try {
      return provider
          .checkMove(
              new VmMoveCheckRequest(
                  vm.id(),
                  vm.externalId(),
                  question.nodes().stream()
                      .filter(node -> !node.id().equals(vm.nodeId()))
                      .toList()))
          .join();
    } catch (RuntimeException e) {
      return VmMoveCheck.impossible("The hypervisor could not be asked: " + e.getMessage());
    }
  }
}
