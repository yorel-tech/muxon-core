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
package com.yorel.muxon.services.instances;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The running and missing copies of Muxon's services and of its database. */
public record PlatformInstances(
    Redundancy redundancy, List<Service> services, List<Copy> copies, Database database) {

  public enum Redundancy {
    /** One copy of everything is all that this setup has. */
    NOT_EXPECTED,
    /** Every copy is there. */
    COMPLETE,
    /** A copy is missing, so the loss of another server may stop Muxon. */
    REDUCED
  }

  public record Service(String name, int expected, int running) {}

  public record Copy(
      UUID id,
      String service,
      String name,
      String server,
      String version,
      Instant startedAt,
      Instant lastSeenAt,
      boolean missing) {}

  /**
   * @param readable false if Muxon's database user may not see the state of the replicas
   * @param running the primary and the replicas that follow it
   */
  public record Database(int expected, int running, boolean readable, List<Replica> replicas) {}

  /**
   * @param state as PostgreSQL names it, for example streaming
   * @param sync as PostgreSQL names it, for example quorum
   */
  public record Replica(String name, String state, String sync, Long lagBytes) {}
}
