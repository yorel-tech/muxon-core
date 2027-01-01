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
package com.yorel.muxon.initializer.service;

import static com.yorel.muxon.common.Constants.BOOTSTRAP_STATUS_KEY;

import com.yorel.muxon.api.enums.BootstrapStatus;
import com.yorel.muxon.initializer.config.BootstrapConfig;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import org.flywaydb.core.api.FlywayException;

/**
 * Waits for the database that another container starts or migrates. On Kubernetes, one job migrates
 * the database, and the pods of the services start at the same time as that job.
 */
public final class DatabaseWait {

  /** Something that is true once the database is ready, and that may fail until then. */
  @FunctionalInterface
  public interface Check {
    boolean isReady() throws SQLException;
  }

  private DatabaseWait() {}

  /** Waits until the database accepts connections. */
  public static void untilReachable(BootstrapConfig config, String password, Duration timeout)
      throws InterruptedException {
    until(
        "the database to accept connections",
        timeout,
        Duration.ofSeconds(2),
        () -> {
          connect(config, password).close();
          return true;
        });
  }

  /**
   * Waits until every migration that this version knows is applied and the first setup is complete.
   * A database that is newer than this version is ready.
   */
  public static void untilMigrated(BootstrapConfig config, String password, Duration timeout)
      throws InterruptedException {
    until(
        "the database to be migrated to this version",
        timeout,
        Duration.ofSeconds(2),
        () ->
            CoreInitializerService.flyway(config, password).info().pending().length == 0
                && isSetUp(config, password));
  }

  public static void until(String what, Duration timeout, Duration pause, Check check)
      throws InterruptedException {
    long end = System.nanoTime() + timeout.toNanos();
    String lastReason = null;
    while (true) {
      String reason;
      try {
        if (check.isReady()) {
          return;
        }
        reason = "not yet";
      } catch (SQLException | FlywayException e) {
        reason = e.getMessage();
      }
      if (System.nanoTime() >= end) {
        throw new IllegalStateException(
            "Waited " + timeout.toSeconds() + " seconds for " + what + ": " + reason);
      }
      if (!reason.equals(lastReason)) {
        System.out.println("Waiting for " + what + ": " + reason);
        lastReason = reason;
      }
      Thread.sleep(pause.toMillis());
    }
  }

  private static boolean isSetUp(BootstrapConfig config, String password) throws SQLException {
    try (var connection = connect(config, password);
        var query =
            connection.prepareStatement(
                "SELECT system_status::text FROM system_init WHERE primary_key = ?")) {
      query.setString(1, BOOTSTRAP_STATUS_KEY);
      var rows = query.executeQuery();
      return rows.next() && !BootstrapStatus.NOTREADY.name().equals(rows.getString(1));
    }
  }

  private static java.sql.Connection connect(BootstrapConfig config, String password)
      throws SQLException {
    var datasource = config.getMuxon().getDatasource();
    return DriverManager.getConnection(datasource.getUrl(), datasource.getUsername(), password);
  }
}
