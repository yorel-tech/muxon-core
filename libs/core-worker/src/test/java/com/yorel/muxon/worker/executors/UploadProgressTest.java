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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class UploadProgressTest {

  private final AtomicLong clock = new AtomicLong();
  private final List<Integer> reported = new ArrayList<>();
  private final UploadProgress progress = new UploadProgress(1000, reported::add, clock::get);

  @Test
  void largeFilesCountForMoreThanSmallOnes() {
    progress.fileDone(100);
    later();
    progress.sending(450);
    later();
    progress.fileDone(900);

    assertEquals(List.of(10, 55, 99), reported);
  }

  @Test
  void frequentCallsAreReportedOncePerInterval() {
    for (int sent = 10; sent <= 500; sent += 10) {
      progress.sending(sent);
    }
    later();
    progress.sending(510);

    assertEquals(List.of(1, 51), reported);
  }

  @Test
  void libraryWithoutBytesReportsNothing() {
    new UploadProgress(0, reported::add, clock::get).fileDone(0);

    assertEquals(List.of(), reported);
  }

  @Test
  void failureToReportDoesNotStopTheUpload() {
    UploadProgress failing =
        new UploadProgress(
            100,
            percent -> {
              throw new IllegalStateException("database is down");
            },
            clock::get);

    failing.sending(50);

    assertEquals(50, failing.percent());
  }

  private void later() {
    clock.addAndGet(Duration.ofSeconds(5).toNanos());
  }
}
