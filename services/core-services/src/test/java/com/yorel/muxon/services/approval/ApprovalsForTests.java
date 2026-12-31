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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;

/** Stands in for the approval rules of an edition. */
public final class ApprovalsForTests {

  private ApprovalsForTests() {}

  /** What {@link #holding()} throws. */
  public static class Held extends RuntimeException {}

  /** Admits everything and remembers it. */
  public record Recording(Approvals approvals, List<GovernedChange> changes) {

    public GovernedChange only() {
      assertEquals(1, changes.size());
      return changes.get(0);
    }
  }

  public static Recording recording() {
    List<GovernedChange> changes = new ArrayList<>();
    return new Recording(with(changes::add), changes);
  }

  public static Approvals holding() {
    return with(
        change -> {
          throw new Held();
        });
  }

  @SuppressWarnings("unchecked")
  static Approvals with(ApprovalGate gate) {
    ObjectProvider<ApprovalGate> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(gate);
    return new Approvals(provider);
  }
}
