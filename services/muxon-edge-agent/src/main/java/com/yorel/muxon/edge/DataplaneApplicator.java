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
package com.yorel.muxon.edge;

import com.yorel.muxon.edge.DataplaneRenderer.DataplaneCommand;
import com.yorel.muxon.edge.DataplaneRenderer.OnFailure;
import java.util.List;

/** Applies iproute2 commands. Benign "exists" / "missing" failures are ignored per command. */
public final class DataplaneApplicator {

  private final CommandRunner runner;

  public DataplaneApplicator(CommandRunner runner) {
    this.runner = runner;
  }

  public void apply(List<DataplaneCommand> commands) {
    if (commands == null) {
      return;
    }
    for (DataplaneCommand command : commands) {
      CommandRunner.Result result = runner.run(command.argv(), null);
      if (result.exitCode() == 0 || tolerated(command.onFailure(), result)) {
        continue;
      }
      throw new EdgeAgentException(
          EdgeAgentException.Reason.APPLY_FAILED,
          "dataplane command failed: " + String.join(" ", command.argv()));
    }
  }

  private static boolean tolerated(OnFailure onFailure, CommandRunner.Result result) {
    String err = (result.stderr() == null ? "" : result.stderr()).toLowerCase();
    return switch (onFailure) {
      case REQUIRE -> false;
      case IGNORE_EXISTS -> err.contains("exist");
      case IGNORE_MISSING -> true;
    };
  }
}
