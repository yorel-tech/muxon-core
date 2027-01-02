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
package com.yorel.muxon.orch.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.db.claims.SingleCopy;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.scheduling.annotation.Scheduled;

/** Scheduled work runs in one copy, or is known to be safe in all of them. */
class ScheduledWorkTest {

  private static final Set<String> SAFE_IN_ALL_COPIES =
      Set.of(
          "ProviderUsageRefresher.refreshAll", // claims each provider
          "VmTuner.start", // claims the run
          "VmMarker.start", // claims the run
          "VmTaskExecutor.resumeCustomizationMonitors", // claims each VM
          "TaskEventProcessor.processTaskEvents", // the queue hands each event to one copy
          "UnifiedTaskPoller.pollAllQueues", // the queue hands each command to one copy
          "UnifiedTaskPoller.releaseExpiredClaims"); // one statement, harmless to repeat

  @Test
  void everyScheduledMethodRunsInOneCopyOrIsSafeInAll() throws Exception {
    Set<String> unprotected = new TreeSet<>();
    var scanner = new ClassPathScanningCandidateComponentProvider(true);
    for (var bean : scanner.findCandidateComponents("com.yorel.muxon")) {
      Class<?> type = Class.forName(bean.getBeanClassName(), false, getClass().getClassLoader());
      Arrays.stream(type.getDeclaredMethods())
          .filter(method -> method.isAnnotationPresent(Scheduled.class))
          .filter(method -> !method.isAnnotationPresent(SingleCopy.class))
          .forEach(method -> unprotected.add(type.getSimpleName() + "." + method.getName()));
    }

    assertEquals(new TreeSet<>(SAFE_IN_ALL_COPIES), unprotected);
  }
}
