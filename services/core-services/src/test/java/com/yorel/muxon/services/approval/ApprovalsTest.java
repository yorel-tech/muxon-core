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
package com.yorel.muxon.services.approval;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ApprovalsTest {

  private final GovernedChange change =
      new GovernedChange(
          GovernedChange.Kind.VM_CREATE,
          UUID.randomUUID(),
          UUID.randomUUID(),
          null,
          "web",
          List.of(),
          null,
          "password=s3cret",
          null);

  @Test
  void withoutAGateEverythingIsAdmitted() {
    assertDoesNotThrow(() -> Approvals.NONE.admit(change));
    assertDoesNotThrow(() -> ApprovalsForTests.with(null).admit(change));
  }

  @Test
  void theGateDecides() {
    assertThrows(ApprovalsForTests.Held.class, () -> ApprovalsForTests.holding().admit(change));
  }

  @Test
  void theRequestIsNotPrinted() {
    assertFalse(change.toString().contains("s3cret"));
  }
}
