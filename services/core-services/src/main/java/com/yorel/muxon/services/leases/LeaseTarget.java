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
package com.yorel.muxon.services.leases;

import java.util.UUID;

/** What a lease is on. */
public record LeaseTarget(Kind kind, UUID id, UUID tenantId) {

  public enum Kind {
    VM,
    STACK
  }

  public static LeaseTarget vm(UUID id, UUID tenantId) {
    return new LeaseTarget(Kind.VM, id, tenantId);
  }

  public static LeaseTarget stack(UUID id, UUID tenantId) {
    return new LeaseTarget(Kind.STACK, id, tenantId);
  }
}
