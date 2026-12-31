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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Tells every copy of Muxon to forget what it cached, because it changed. The database carries the
 * message, so it arrives if and when the change is committed. {@link CacheChangeListener} receives
 * it.
 */
public class CacheChanges {

  public static final String CHANNEL = "muxon_cache";

  /** Role bindings and what follows from them, by the external ID of the user. */
  public static final String ROLE_BINDINGS = "role-bindings";

  public static final String CUSTOM_ROLES = "custom-roles";

  /** Which directory groups a user is in, by the external ID of the user. */
  public static final String GROUPS = "groups";

  /** Whether an account may sign in, by the external ID of the user. */
  public static final String ACCOUNTS = "accounts";

  public static final String IDENTITY_PROVIDERS = "identity-providers";
  public static final String PLUGINS = "plugins";

  private static final Logger log = LoggerFactory.getLogger(CacheChanges.class);
  private static final String ANNOUNCE = "SELECT pg_notify('" + CHANNEL + "', ?)";

  private final JdbcOperations db;
  private final Map<String, Consumer<String>> caches = new ConcurrentHashMap<>();

  public CacheChanges(JdbcOperations db) {
    this.db = db;
  }

  /**
   * @param cache one of the names above, or one of an edition of its own, without a colon
   * @param forget gets the key whose entry changed, or null when all entries have to go. It may be
   *     called more than once for a change.
   */
  public void onChange(String cache, Consumer<String> forget) {
    caches.merge(cache, forget, Consumer::andThen);
  }

  /** Call within the transaction of the change. This copy forgets the entry once it commits. */
  public void changed(String cache, String key) {
    announce(cache, cache + ":" + key, key);
  }

  public void changedAll(String cache) {
    announce(cache, cache, null);
  }

  private void announce(String cache, String message, String key) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      db.queryForList(ANNOUNCE, message);
      // A request that runs before the commit would cache the old state again.
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              forget(cache, key);
            }
          });
      return;
    }
    forget(cache, key);
    try {
      db.queryForList(ANNOUNCE, message);
    } catch (DataAccessException e) {
      // The change is made already. The other copies forget it with their contact to the database.
      log.warn("Could not announce the change of {}: {}", message, e.getMessage());
    }
  }

  /** Handles a message of any copy, also of this one. */
  void received(String message) {
    int colon = message.indexOf(':');
    if (colon < 0) {
      forget(message, null);
    } else {
      forget(message.substring(0, colon), message.substring(colon + 1));
    }
  }

  boolean hasCaches() {
    return !caches.isEmpty();
  }

  void forgetAll() {
    caches.values().forEach(forget -> forget.accept(null));
  }

  private void forget(String cache, String key) {
    Consumer<String> forget = caches.get(cache);
    if (forget != null) {
      forget.accept(key);
    }
  }
}
