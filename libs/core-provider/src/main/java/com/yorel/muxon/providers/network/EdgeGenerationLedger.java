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
package com.yorel.muxon.providers.network;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Remembers the active edge generation per VPC. A second delivery with the same content keeps that
 * generation; changed content advances it by one.
 */
public final class EdgeGenerationLedger {

  private final Map<UUID, EdgeDesiredState> active = new HashMap<>();

  public synchronized EdgeDesiredState accept(EdgeDesiredState built) {
    if (built == null || built.vpcId() == null) {
      throw new IllegalArgumentException("vpcId is required");
    }
    EdgeDesiredState next = EdgeDesiredStateBuilder.coalesce(built, active.get(built.vpcId()));
    active.put(next.vpcId(), next);
    return next;
  }

  public synchronized EdgeDesiredState active(UUID vpcId) {
    return active.get(vpcId);
  }
}
