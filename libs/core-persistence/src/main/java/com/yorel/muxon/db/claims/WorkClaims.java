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

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Work that only one copy of Muxon may do at a time, claimed in the table {@code work_claims}.
 * Claims are renewed in the background for as long as they are open. When a copy dies, its claims
 * end by themselves and another copy can take the work over.
 */
public class WorkClaims implements ExclusiveWork, InitializingBean, DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(WorkClaims.class);

  private static final String CLAIM_FREE =
      "INSERT INTO work_claims (name, claim_id, claimed_until)"
          + " VALUES (?, ?, now() + ? * interval '1 millisecond') ON CONFLICT (name) DO NOTHING";
  private static final String TAKE_OVER =
      "UPDATE work_claims SET claim_id = ?, claimed_until = now() + ? * interval '1 millisecond'"
          + " WHERE name = ? AND claimed_until < now()";
  private static final String RENEW =
      "UPDATE work_claims SET claimed_until = now() + ? * interval '1 millisecond'"
          + " WHERE name = ? AND claim_id = ?";
  private static final String RELEASE = "DELETE FROM work_claims WHERE name = ? AND claim_id = ?";

  private final JdbcOperations db;
  private final TransactionOperations ownTransaction;
  private final Duration timeout;
  private final LongSupplier nanoTime;
  private final DatabaseContact contact;
  private final Map<UUID, Held> open = new ConcurrentHashMap<>();
  private ScheduledExecutorService renewals;

  /**
   * @param ownTransaction runs work in a transaction of its own, whatever the caller has open
   * @param timeout how long a claim lasts without being renewed
   */
  public WorkClaims(JdbcOperations db, TransactionOperations ownTransaction, Duration timeout) {
    this(db, ownTransaction, timeout, System::nanoTime);
  }

  WorkClaims(
      JdbcOperations db,
      TransactionOperations ownTransaction,
      Duration timeout,
      LongSupplier nanoTime) {
    this.db = db;
    this.ownTransaction = ownTransaction;
    this.timeout = timeout;
    this.nanoTime = nanoTime;
    this.contact = new DatabaseContact(timeout.dividedBy(3), nanoTime);
  }

  @Override
  public void afterPropertiesSet() {
    renewals =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("work-claims").factory());
    long every = timeout.toMillis() / 12;
    renewals.scheduleWithFixedDelay(this::renew, 0, every, TimeUnit.MILLISECONDS);
  }

  @Override
  public void destroy() {
    if (renewals != null) {
      renewals.shutdownNow();
    }
  }

  @Override
  public Optional<Claim> tryClaim(String name) {
    UUID id = UUID.randomUUID();
    long asked = nanoTime.getAsLong();
    if (!update(CLAIM_FREE, name, id, timeout.toMillis())) {
      // After an outage of the database, claims have ended although their holders are alive.
      if (!contact.hasLasted(timeout.dividedBy(2))
          || !update(TAKE_OVER, id, timeout.toMillis(), name)) {
        return Optional.empty();
      }
      log.info("Took over '{}' from a copy that no longer renews it", name);
    }
    Held claim = new Held(name, id, asked);
    open.put(id, claim);
    return Optional.of(claim);
  }

  /** Renews every open claim, and notes whether the database answers. */
  void renew() {
    try {
      if (open.isEmpty()) {
        db.queryForObject("SELECT 1", Integer.class);
      }
      Set<Held> lost = new HashSet<>();
      for (Held claim : List.copyOf(open.values())) {
        long asked = nanoTime.getAsLong();
        if (update(RENEW, timeout.toMillis(), claim.name, claim.id)) {
          claim.renewed = asked;
        } else if (open.remove(claim.id) != null) {
          lost.add(claim);
        }
      }
      contact.reached();
      lost.forEach(claim -> log.warn("Another copy has taken over '{}'", claim.name));
    } catch (RuntimeException e) {
      contact.lost();
      log.warn("Claims on work could not be renewed: {}", e.getMessage());
    }
  }

  private boolean update(String sql, Object... values) {
    return Boolean.TRUE.equals(ownTransaction.execute(tx -> db.update(sql, values) == 1));
  }

  private final class Held implements Claim {
    private final String name;
    private final UUID id;
    private volatile long renewed;

    private Held(String name, UUID id, long renewed) {
      this.name = name;
      this.id = id;
      this.renewed = renewed;
    }

    @Override
    public boolean held() {
      return open.containsKey(id) && nanoTime.getAsLong() - renewed < timeout.toNanos();
    }

    @Override
    public void close() {
      if (open.remove(id) == null) {
        return;
      }
      try {
        update(RELEASE, name, id);
      } catch (RuntimeException e) {
        log.warn("The claim on '{}' stays until it expires: {}", name, e.getMessage());
      }
    }
  }
}
