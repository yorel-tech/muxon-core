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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.jdbc.core.JdbcOperations;

class CacheChangeListenerTest {

  private final CacheChanges changes = new CacheChanges(mock(JdbcOperations.class));
  private final List<String> forgotten = new CopyOnWriteArrayList<>();
  private final Connection connection = mock(Connection.class);
  private final PGConnection postgres = mock(PGConnection.class);

  @BeforeEach
  void connect() throws SQLException {
    when(connection.unwrap(PGConnection.class)).thenReturn(postgres);
    when(connection.createStatement()).thenReturn(mock(Statement.class));
  }

  private static PGNotification[] message(String text) {
    PGNotification notification = mock(PGNotification.class);
    when(notification.getParameter()).thenReturn(text);
    return new PGNotification[] {notification};
  }

  @Test
  void aMessageCountsTwiceForRequestsThatWereReadingTheOldState() throws SQLException {
    changes.onChange("roles", forgotten::add);
    CacheChangeListener listener = new CacheChangeListener(changes, () -> connection);
    PGNotification[] message = message("roles:alice");
    when(connection.isValid(anyInt())).thenReturn(true);
    when(postgres.getNotifications(anyInt())).thenReturn(message, null, null);

    listener.receive(connection);
    assertEquals(List.of("alice"), forgotten);
    listener.receive(connection);
    listener.receive(connection);
    assertEquals(List.of("alice", "alice"), forgotten);
  }

  @Test
  void aServerThatDoesNotAnswerCountsAsAnInterruption() throws SQLException {
    CacheChangeListener listener = new CacheChangeListener(changes, () -> connection);
    when(connection.isValid(anyInt())).thenReturn(false);

    assertThrows(SQLException.class, () -> listener.receive(connection));
  }

  @Test
  void everythingIsForgottenWithoutContactAndAgainAfterIt() throws Exception {
    // Once for the lost connection, once for the failed attempt and once when it listens again.
    CountDownLatch cleared = new CountDownLatch(3);
    changes.onChange("roles", key -> cleared.countDown());
    CountDownLatch attempts = new CountDownLatch(3);
    when(postgres.getNotifications(anyInt())).thenThrow(new SQLException("cut"));
    CacheChangeListener listener =
        new CacheChangeListener(
            changes,
            () -> {
              attempts.countDown();
              if (attempts.getCount() == 1) {
                throw new SQLException("still away");
              }
              return connection;
            });

    listener.start();
    try {
      assertTrue(cleared.await(10, TimeUnit.SECONDS));
      assertTrue(attempts.await(10, TimeUnit.SECONDS));
    } finally {
      listener.stop();
    }
  }

  @Test
  void aServiceWithoutCachesDoesNotConnect() {
    CacheChangeListener listener =
        new CacheChangeListener(
            changes,
            () -> {
              throw new AssertionError("must not connect");
            });

    listener.start();

    assertFalse(listener.isRunning());
  }
}
