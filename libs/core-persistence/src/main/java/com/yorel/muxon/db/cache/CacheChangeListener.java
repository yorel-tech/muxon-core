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

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Waits for the messages of {@link CacheChanges} on a database connection of its own. After that
 * connection was interrupted, it forgets everything that is cached, because it may have missed a
 * message.
 */
public class CacheChangeListener implements SmartLifecycle {

  /** Opens a connection to the server itself. A pooler in transaction mode passes nothing on. */
  @FunctionalInterface
  public interface Connections {
    Connection open() throws SQLException;
  }

  private static final Logger log = LoggerFactory.getLogger(CacheChangeListener.class);
  private static final int WAIT_MILLIS = 1000;
  private static final int CHECK_SECONDS = 2;

  private final CacheChanges changes;
  private final Connections connections;

  /**
   * Messages to handle once more. A request that read the old state just before the change was
   * committed may have cached it just after the message arrived.
   */
  private Set<String> again = new LinkedHashSet<>();

  private volatile Thread thread;

  public CacheChangeListener(CacheChanges changes, Connections connections) {
    this.changes = changes;
    this.connections = connections;
  }

  @Override
  public void start() {
    if (!changes.hasCaches()) {
      return;
    }
    thread = Thread.ofPlatform().daemon().name("cache-changes").unstarted(this::run);
    thread.start();
  }

  @Override
  public void stop() {
    Thread running = thread;
    thread = null;
    if (running != null) {
      running.interrupt();
    }
  }

  @Override
  public boolean isRunning() {
    return thread != null;
  }

  private boolean isCurrent() {
    return Thread.currentThread() == thread;
  }

  private void run() {
    boolean lost = false;
    while (isCurrent()) {
      try (Connection connection = connections.open()) {
        try (Statement statement = connection.createStatement()) {
          statement.execute("LISTEN " + CacheChanges.CHANNEL);
        }
        changes.forgetAll();
        if (lost) {
          log.info("Receiving cache changes again");
          lost = false;
        }
        while (isCurrent()) {
          receive(connection);
        }
      } catch (SQLException | RuntimeException e) {
        if (!isCurrent()) {
          return;
        }
        if (!lost) {
          log.warn("Not receiving cache changes, trying again: {}", e.getMessage());
          lost = true;
        }
        forgetWithoutContact();
        pause();
      }
    }
  }

  /** Waits a moment for messages, and fails if the server does not answer any more. */
  void receive(Connection connection) throws SQLException {
    PGNotification[] received = connection.unwrap(PGConnection.class).getNotifications(WAIT_MILLIS);
    Set<String> messages = new LinkedHashSet<>();
    if (received != null) {
      for (PGNotification notification : received) {
        messages.add(notification.getParameter());
      }
    } else if (!connection.isValid(CHECK_SECONDS)) {
      throw new SQLException("The database does not answer");
    }
    again.forEach(changes::received);
    messages.forEach(changes::received);
    again = messages;
  }

  private void forgetWithoutContact() {
    try {
      changes.forgetAll();
    } catch (RuntimeException e) {
      log.debug("Could not refresh a cache without the database: {}", e.getMessage());
    }
  }

  private void pause() {
    try {
      Thread.sleep(WAIT_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
