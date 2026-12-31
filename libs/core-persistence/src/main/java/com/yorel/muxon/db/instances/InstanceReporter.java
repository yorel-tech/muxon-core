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

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reports in the database that this copy of a service runs. It has a thread of its own, so that
 * long scheduled work does not make a copy look lost. All times are the database's.
 */
public class InstanceReporter implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(InstanceReporter.class);

  private final JdbcTemplate db;
  private final String service;
  private final String name;
  private final String server;
  private final String version;
  private final Duration interval;
  private final UUID id = UUID.randomUUID();

  private ScheduledExecutorService thread;
  private boolean failing;

  public InstanceReporter(
      JdbcTemplate db,
      String service,
      String name,
      String server,
      String version,
      Duration interval) {
    this.db = db;
    this.service = service;
    this.name = name;
    this.server = server;
    this.version = version;
    this.interval = interval;
  }

  public UUID id() {
    return id;
  }

  void report() {
    try {
      db.update(
          "INSERT INTO service_instances"
              + " (id, service, name, server, version, started_at, last_seen_at)"
              + " VALUES (?, ?, ?, ?, ?, now(), now())"
              + " ON CONFLICT (id) DO UPDATE SET last_seen_at = now(), stopped_at = NULL",
          id,
          service,
          name,
          server,
          version);
      db.update("DELETE FROM service_instances WHERE last_seen_at < now() - interval '1 day'");
      failing = false;
    } catch (RuntimeException e) {
      // The database is away, for example while another server takes over. The next report counts.
      if (!failing) {
        log.warn("This copy of {} could not report that it runs: {}", service, e.getMessage());
      }
      failing = true;
    }
  }

  private void reportStop() {
    try {
      db.update("UPDATE service_instances SET stopped_at = now() WHERE id = ?", id);
    } catch (RuntimeException e) {
      log.warn("This copy of {} could not report that it stops: {}", service, e.getMessage());
    }
  }

  @Override
  public synchronized void start() {
    if (thread != null) {
      return;
    }
    thread =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("instance-report").factory());
    thread.scheduleWithFixedDelay(this::report, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  @Override
  public synchronized void stop() {
    if (thread == null) {
      return;
    }
    thread.shutdown();
    try {
      // A report that is still under way would undo the stop.
      if (!thread.awaitTermination(5, TimeUnit.SECONDS)) {
        thread.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    thread = null;
    reportStop();
  }

  @Override
  public synchronized boolean isRunning() {
    return thread != null;
  }
}
