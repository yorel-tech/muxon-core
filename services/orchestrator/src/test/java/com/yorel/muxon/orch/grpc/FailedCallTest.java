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
package com.yorel.muxon.orch.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

class FailedCallTest {

  private static Status.Code code(Exception failure) {
    return FailedCall.toStatus(failure).getStatus().getCode();
  }

  @Test
  void callersRepeatACallOnlyWhenTheDatabaseWasAway() {
    assertEquals(Status.Code.UNAVAILABLE, code(new DataAccessResourceFailureException("gone")));
    assertEquals(Status.Code.UNAVAILABLE, code(new CannotCreateTransactionException("gone")));
    assertEquals(Status.Code.INVALID_ARGUMENT, code(new IllegalArgumentException("no such VM")));
    assertEquals(Status.Code.INTERNAL, code(new IllegalStateException("boom")));
  }
}
