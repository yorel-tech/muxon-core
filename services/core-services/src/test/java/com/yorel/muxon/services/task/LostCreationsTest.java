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
package com.yorel.muxon.services.task;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.repository.VmRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class LostCreationsTest {

  @Mock VmRepository vms;
  @InjectMocks TaskMonitoringService monitoring;

  @Test
  void vmsThatWaitForMoreThanFiveMinutesWithoutAJobFail() {
    UUID vm = UUID.randomUUID();
    when(vms.findWithLostCreation(
            argThat(
                before -> {
                  long age = Duration.between(before, Instant.now()).toSeconds();
                  return age >= 300 && age < 310;
                })))
        .thenReturn(List.of(vm));

    monitoring.failLostCreations();

    verify(vms).markCreateDispatchFailed(vm);
  }
}
