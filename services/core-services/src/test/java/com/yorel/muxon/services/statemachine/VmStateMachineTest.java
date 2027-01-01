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
package com.yorel.muxon.services.statemachine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.enums.VmStatus;
import org.junit.jupiter.api.Test;

class VmStateMachineTest {

  @Test
  void aMoveNeverChangesTheStatusOfTheVm() {
    for (JobStatus status : JobStatus.values()) {
      assertNull(VmStateMachine.getTargetStateForTask(JobType.VM_MIGRATE, status));
    }
    assertEquals(
        VmStatus.ERROR, VmStateMachine.getTargetStateForTask(JobType.VM_CREATE, JobStatus.FAILED));
  }
}
