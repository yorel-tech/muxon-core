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
package com.yorel.muxon.services.placement;

import java.util.UUID;

/**
 * Lets new VMs name a placement group, a CPU type or devices. Only the Enterprise edition has one,
 * and also the endpoints that create these. The rules themselves are kept by Core.
 */
public interface PlacementPolicy {

  /** Throws if the caller may not see the placement groups of the tenant. */
  void requireGroupAccess(UUID tenantId);
}
