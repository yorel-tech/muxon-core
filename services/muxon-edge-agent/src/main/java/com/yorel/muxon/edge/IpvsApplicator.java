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

import com.yorel.muxon.edge.CommandRunner.Result;
import com.yorel.muxon.edge.IpvsRenderer.VirtualService;
import java.util.ArrayList;
import java.util.List;

/**
 * Applies one IPVS generation and remembers it so the next generation can delete stale services.
 */
public final class IpvsApplicator {

  private final CommandRunner runner;
  private List<VirtualService> owned = List.of();

  public IpvsApplicator(CommandRunner runner) {
    this.runner = runner;
  }

  public void apply(List<VirtualService> desired) {
    List<VirtualService> next = desired == null ? List.of() : desired;
    for (List<String> argv : IpvsPlanner.plan(owned, next)) {
      Result result = runner.run(argv, null);
      if (result.exitCode() != 0) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.APPLY_FAILED,
            "ipvsadm failed: " + String.join(" ", argv) + " " + result.stderr());
      }
    }
    owned = List.copyOf(next);
  }

  public List<VirtualService> owned() {
    return new ArrayList<>(owned);
  }
}
