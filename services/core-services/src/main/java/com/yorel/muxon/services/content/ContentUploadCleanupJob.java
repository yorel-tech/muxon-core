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
package com.yorel.muxon.services.content;

import com.yorel.muxon.db.claims.SingleCopy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Removes uploads that were not completed in time, and files that no upload needs any more. */
@Component
public class ContentUploadCleanupJob {

  private final ContentUploads uploads;
  private final UploadStaging staging;

  ContentUploadCleanupJob(ContentUploads uploads, UploadStaging staging) {
    this.uploads = uploads;
    this.staging = staging;
  }

  @SingleCopy
  @Scheduled(initialDelay = 300_000, fixedDelay = 3_600_000)
  public void removeExpiredUploads() {
    uploads.removeExpired();
    staging.deleteAllExcept(uploads.open());
  }
}
