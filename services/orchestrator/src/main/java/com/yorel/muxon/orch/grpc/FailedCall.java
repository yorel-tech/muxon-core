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

import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.spi.queue.CommandInterruptedException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What a caller is told about a call that failed. */
final class FailedCall {

  private static final Logger log = LoggerFactory.getLogger(FailedCall.class);

  private FailedCall() {}

  static StatusRuntimeException toStatus(Exception failure) {
    if (failure instanceof IllegalArgumentException) {
      return Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException();
    }
    try {
      Interruptions.rethrow(failure);
    } catch (CommandInterruptedException e) {
      log.warn("A call could not be answered: {}", failure.getMessage());
      // Callers repeat these, on another orchestrator if there is one.
      return Status.UNAVAILABLE.withDescription(e.getMessage()).asRuntimeException();
    }
    log.error("A call failed", failure);
    return Status.INTERNAL.withDescription(failure.getMessage()).asRuntimeException();
  }
}
