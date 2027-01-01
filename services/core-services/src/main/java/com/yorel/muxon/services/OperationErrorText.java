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
package com.yorel.muxon.services;

import com.yorel.muxon.db.placement.Refusal;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Words the error of a failed operation for the caller. Hypervisor errors name nodes, addresses,
 * paths and storage, so only callers with {@link InfrastructureAccess} get them as they are.
 *
 * <p>Everyone else gets one of the fixed texts below. No part of the original is copied into them,
 * because a node or storage can have any name and so cannot be found and cut out reliably.
 */
@Component
public class OperationErrorText {

  static final String UNKNOWN =
      "The operation failed. Ask a system administrator, who can see the details.";

  private record Rule(Pattern pattern, String text) {
    static Rule of(String regex, String text) {
      return new Rule(Pattern.compile(regex, Pattern.CASE_INSENSITIVE), text);
    }
  }

  /** The first match counts, so a lock that timed out is reported as a lock. */
  private static final List<Rule> RULES =
      List.of(
          Rule.of(
              "^A backup of this VM is running",
              "A backup of this VM is running. Try again when it is done."),
          Rule.of(
              "can't lock|\\block(ed)?\\b",
              "The VM is locked by another operation. Try again in a few minutes."),
          Rule.of(
              "no space left|(not enough|insufficient|out of) (free |disk |storage )*space",
              "There is not enough storage space. Ask a system administrator."),
          Rule.of(
              "(not enough|insufficient|out of|cannot allocate) (free )?memory",
              "There is not enough memory to run the VM. Ask a system administrator."),
          Rule.of(
              "snapshot feature is not (available|supported)|does not support snapshot",
              "The storage of this VM does not support snapshots."),
          Rule.of(
              "not most recent snapshot", "This storage can only revert to the newest snapshot."),
          Rule.of(
              "not (yet )?(implemented|supported)", "This operation is not supported for this VM."),
          Rule.of("\\bis already running\\b", "The VM is already running."),
          Rule.of("\\bis already stopped\\b", "The VM is already stopped."),
          Rule.of("\\bis already suspended\\b", "The VM is already suspended."),
          Rule.of("^VM is not running$", "The VM is not running."),
          Rule.of("^VM is not suspended$", "The VM is not suspended."),
          Rule.of("^Replication was cancelled$", "Replication was cancelled"),
          Rule.of(
              "timed out|time-?out|still running",
              "The operation took too long, and may still finish. Check the VM before you try"
                  + " again."),
          Rule.of(
              "unreachable|failed to connect|connection (refused|reset|failed)|no route to host",
              "The hypervisor could not be reached. Try again later, or ask a system"
                  + " administrator."));

  private final InfrastructureAccess infrastructureAccess;

  public OperationErrorText(InfrastructureAccess infrastructureAccess) {
    this.infrastructureAccess = infrastructureAccess;
  }

  /** The error as the caller may see it. Null and blank stay as they are: nothing has failed. */
  public String forCaller(String error) {
    if (error == null || error.isBlank() || infrastructureAccess.isAllowed()) {
      return error;
    }
    if (error.startsWith(Refusal.PREFIX)) {
      // What follows names the servers.
      return error.split(Pattern.quote(Refusal.DETAILS), 2)[0];
    }
    return RULES.stream()
        .filter(rule -> rule.pattern().matcher(error).find())
        .map(Rule::text)
        .findFirst()
        .orElse(UNKNOWN);
  }
}
