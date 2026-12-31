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

import com.yorel.muxon.db.claims.SingleCopy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Remembers when the database last had all its copies. The database itself does not. */
@Component
public class DatabaseCopiesJob {

  private final PlatformInstancesService instances;

  public DatabaseCopiesJob(PlatformInstancesService instances) {
    this.instances = instances;
  }

  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.instances.database-initial-delay-ms:10000}",
      fixedDelayString = "${muxon.instances.database-interval-ms:15000}")
  public void record() {
    instances.recordDatabase();
  }
}
