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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class LatencyStatsTest {

  @Test
  void percentilesAreTakenFromTheSortedDurations() {
    LatencyStats stats = new LatencyStats();
    for (int millis = 100; millis >= 1; millis--) {
      stats.record(Duration.ofMillis(millis));
    }

    assertEquals(50, stats.percentile(50));
    assertEquals(95, stats.percentile(95));
    assertEquals(100, stats.percentile(100));
  }

  @Test
  void failuresAreCountedApartFromDurations() {
    LatencyStats stats = new LatencyStats();
    stats.fail("500");

    assertEquals(0, stats.percentile(95));
    assertEquals("| list | 0 | 1 | 0 | 0 | 0 | 0 |", stats.row("list"));
  }
}
