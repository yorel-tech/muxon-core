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
package com.yorel.muxon.db.instances;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;

class InstanceReporterTest {

  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final InstanceReporter reporter =
      new InstanceReporter(db, "orchestrator", "pod-1", "ha1", "1.2.0", Duration.ofMillis(20));

  private int report() {
    return db.update(
        contains("INSERT INTO service_instances"),
        eq(reporter.id()),
        eq("orchestrator"),
        eq("pod-1"),
        eq("ha1"),
        eq("1.2.0"));
  }

  @Test
  void aDatabaseThatIsAwayDoesNotEndTheReports() {
    when(report()).thenThrow(new QueryTimeoutException("away")).thenReturn(1);

    reporter.start();
    try {
      verify(db, timeout(5000).atLeast(3))
          .update(contains("INSERT INTO service_instances"), any(), any(), any(), any(), any());
    } finally {
      reporter.stop();
    }
  }

  @Test
  void aCopyThatEndsSaysSoAfterItsLastReport() {
    reporter.start();
    assertTrue(reporter.isRunning());
    verify(db, timeout(5000).atLeast(1))
        .update(contains("INSERT INTO service_instances"), any(), any(), any(), any(), any());
    reporter.stop();

    assertFalse(reporter.isRunning());
    var order = inOrder(db);
    order
        .verify(db, atLeast(1))
        .update(contains("INSERT INTO service_instances"), any(), any(), any(), any(), any());
    order.verify(db).update(contains("SET stopped_at = now()"), eq(reporter.id()));
    order.verifyNoMoreInteractions();
  }
}
