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
package com.yorel.muxon.scale;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Durations of one kind of request, and how many of them failed. Safe to use from many threads. */
final class LatencyStats {

  private final List<Long> millis = Collections.synchronizedList(new ArrayList<>());
  private final List<String> failures = Collections.synchronizedList(new ArrayList<>());

  void record(Duration duration) {
    millis.add(duration.toMillis());
  }

  void fail(String reason) {
    failures.add(reason);
  }

  int count() {
    return millis.size();
  }

  List<String> failures() {
    synchronized (failures) {
      return List.copyOf(failures);
    }
  }

  /** Nearest-rank percentile in milliseconds, or 0 when nothing was recorded. */
  long percentile(int percent) {
    List<Long> sorted;
    synchronized (millis) {
      sorted = new ArrayList<>(millis);
    }
    if (sorted.isEmpty()) {
      return 0;
    }
    Collections.sort(sorted);
    int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
    return sorted.get(Math.max(rank, 1) - 1);
  }

  /** A Markdown table row: name, requests, failures, p50, p95, p99 and the slowest. */
  String row(String name) {
    return "| %s | %d | %d | %d | %d | %d | %d |"
        .formatted(
            name,
            count(),
            failures().size(),
            percentile(50),
            percentile(95),
            percentile(99),
            percentile(100));
  }
}
