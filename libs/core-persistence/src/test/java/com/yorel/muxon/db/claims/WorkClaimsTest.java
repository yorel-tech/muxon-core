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
package com.yorel.muxon.db.claims;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.transaction.support.TransactionOperations;

/** The SQL itself is tested on PostgreSQL, in the integration tests. */
class WorkClaimsTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(120);

  private final JdbcOperations db = mock(JdbcOperations.class);
  private long now;
  private final WorkClaims claims =
      new WorkClaims(db, TransactionOperations.withoutTransaction(), TIMEOUT, () -> now);

  @BeforeEach
  void free() {
    answer("INSERT", 1);
    answer("DELETE", 1);
  }

  private void answer(String statement, int rows) {
    when(db.update(startsWith(statement), any(Object[].class))).thenReturn(rows);
  }

  /** Renewals happen every ten seconds. */
  private void pass(int seconds) {
    for (int i = 0; i < seconds; i += 10) {
      now += Duration.ofSeconds(10).toNanos();
      claims.renew();
    }
  }

  @Test
  void freeWorkIsDoneAndReleased() {
    AtomicInteger runs = new AtomicInteger();

    assertTrue(claims.runIfFree("job:a", runs::incrementAndGet));

    assertEquals(1, runs.get());
    verify(db).update(startsWith("DELETE"), any(Object[].class));
  }

  @Test
  void failedWorkIsReleasedToo() {
    assertThrows(
        IllegalStateException.class,
        () ->
            claims.runIfFree(
                "job:a",
                () -> {
                  throw new IllegalStateException("boom");
                }));

    verify(db).update(startsWith("DELETE"), any(Object[].class));
  }

  @Test
  void busyWorkIsSkipped() {
    pass(200);
    answer("INSERT", 0);
    answer("UPDATE", 0);

    assertFalse(claims.runIfFree("job:a", () -> assertTrue(false, "must not run")));
    assertThrows(IllegalStateException.class, () -> claims.claim("job:a", Duration.ZERO));
  }

  @Test
  void anExpiredClaimIsTakenOverOnlyAfterLastingContactWithTheDatabase() {
    answer("INSERT", 0);
    answer("UPDATE", 1);
    pass(10);
    assertTrue(claims.tryClaim("job:a").isEmpty());
    verify(db, never()).update(startsWith("UPDATE"), any(Object[].class));

    pass(60);
    assertTrue(claims.tryClaim("job:a").isPresent());
  }

  @Test
  void anOpenClaimIsRenewed() {
    answer("UPDATE", 1);
    ExclusiveWork.Claim claim = claims.tryClaim("job:a").orElseThrow();

    pass(600);

    assertTrue(claim.held());
    verify(db, times(60)).update(startsWith("UPDATE"), any(Object[].class));
  }

  @Test
  void aClaimThatAnotherCopyTookIsLostAndNotReleased() {
    answer("UPDATE", 0);
    ExclusiveWork.Claim claim = claims.tryClaim("job:a").orElseThrow();

    pass(10);

    assertFalse(claim.held());
    claim.close();
    verify(db, never()).update(startsWith("DELETE"), any(Object[].class));
  }

  @Test
  void aClaimIsNotTrustedWhenItCouldNotBeRenewed() {
    when(db.update(startsWith("UPDATE"), any(Object[].class)))
        .thenThrow(new DataAccessResourceFailureException("gone"));
    ExclusiveWork.Claim claim = claims.tryClaim("job:a").orElseThrow();

    pass(110);
    assertTrue(claim.held());
    pass(10);
    assertFalse(claim.held());
  }

  @Test
  void aReleaseThatFailsDoesNotFailTheWork() {
    when(db.update(startsWith("DELETE"), any(Object[].class)))
        .thenThrow(new DataAccessResourceFailureException("gone"));

    assertTrue(claims.runIfFree("job:a", () -> {}));
  }
}
