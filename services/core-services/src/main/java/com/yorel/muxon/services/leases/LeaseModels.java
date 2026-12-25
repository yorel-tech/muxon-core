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

import com.yorel.muxon.api.model.LeaseInfo;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** The API model of a lease. */
public final class LeaseModels {

  private LeaseModels() {}

  public static LeaseInfo toModel(LeaseService.LeaseView view) {
    return new LeaseInfo()
        .expiresAt(time(view.lease().expiresAt()))
        .expired(view.expired())
        .source(LeaseInfo.SourceEnum.fromValue(view.lease().target().kind().name()))
        .renewals(view.lease().renewals())
        .deletesAt(time(view.deletesAt()));
  }

  private static OffsetDateTime time(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
