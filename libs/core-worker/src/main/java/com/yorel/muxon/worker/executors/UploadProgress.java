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

import java.time.Duration;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns bytes sent into a percentage of a whole upload. Reports at most every few seconds, and only
 * when the percentage has changed. It stays below 100 until the upload is reported complete,
 * because the storage still has to save the last file after receiving it.
 */
final class UploadProgress {

  private static final Logger log = LoggerFactory.getLogger(UploadProgress.class);
  private static final int MAX_PERCENT = 99;
  private static final long REPORT_INTERVAL_NANOS = Duration.ofSeconds(3).toNanos();

  private final long totalBytes;
  private final IntConsumer report;
  private final LongSupplier nanoClock;
  private long doneBytes;
  private int percent;
  private int reportedPercent;
  private long reportedAt;

  UploadProgress(long totalBytes, IntConsumer report) {
    this(totalBytes, report, System::nanoTime);
  }

  UploadProgress(long totalBytes, IntConsumer report, LongSupplier nanoClock) {
    this.totalBytes = totalBytes;
    this.report = report;
    this.nanoClock = nanoClock;
    this.reportedAt = nanoClock.getAsLong() - REPORT_INTERVAL_NANOS;
  }

  /** The current file has had this many bytes sent. */
  void sending(long bytesOfCurrentFile) {
    update(doneBytes + bytesOfCurrentFile);
  }

  void fileDone(long bytes) {
    doneBytes += bytes;
    update(doneBytes);
  }

  int percent() {
    return percent;
  }

  private void update(long bytes) {
    if (totalBytes <= 0) {
      return;
    }
    percent = (int) Math.min(MAX_PERCENT, bytes * 100.0 / totalBytes);
    long now = nanoClock.getAsLong();
    if (percent == reportedPercent || now - reportedAt < REPORT_INTERVAL_NANOS) {
      return;
    }
    reportedPercent = percent;
    reportedAt = now;
    try {
      report.accept(percent);
    } catch (Exception e) {
      log.warn("Failed to report upload progress: {}", e.getMessage());
    }
  }
}
