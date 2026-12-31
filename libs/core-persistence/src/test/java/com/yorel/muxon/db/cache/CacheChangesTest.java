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
package com.yorel.muxon.db.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The messages themselves are tested on PostgreSQL, in the integration tests. */
class CacheChangesTest {

  private final JdbcOperations db = mock(JdbcOperations.class);
  private final CacheChanges changes = new CacheChanges(db);
  private final List<String> forgotten = new ArrayList<>();

  CacheChangesTest() {
    changes.onChange("roles", key -> forgotten.add("roles " + key));
    changes.onChange("groups", key -> forgotten.add("groups " + key));
  }

  @AfterEach
  void endTransaction() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void aChangeIsForgottenHereAndAnnounced() {
    changes.changed("roles", "alice");
    changes.changedAll("groups");

    assertEquals(List.of("roles alice", "groups null"), forgotten);
    verify(db).queryForList("SELECT pg_notify('muxon_cache', ?)", "roles:alice");
    verify(db).queryForList("SELECT pg_notify('muxon_cache', ?)", "groups");
  }

  @Test
  void withinATransactionTheEntryStaysUntilTheCommit() {
    TransactionSynchronizationManager.initSynchronization();

    changes.changed("roles", "alice");

    verify(db).queryForList(anyString(), (Object) ArgumentMatchers.eq("roles:alice"));
    assertEquals(List.of(), forgotten);
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    assertEquals(List.of("roles alice"), forgotten);
  }

  @Test
  void aChangeThatIsAlreadyMadeDoesNotFailWhenItCannotBeAnnounced() {
    when(db.queryForList(anyString(), (Object) ArgumentMatchers.any()))
        .thenThrow(new DataAccessResourceFailureException("gone"));

    changes.changed("roles", "alice");

    assertEquals(List.of("roles alice"), forgotten);
  }

  @Test
  void aMessageClearsTheEntryItNames() {
    changes.received("roles:realm:alice");
    changes.received("groups");
    changes.received("a cache of a newer version:x");

    assertEquals(List.of("roles realm:alice", "groups null"), forgotten);
  }
}
