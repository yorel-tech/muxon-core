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
package com.yorel.muxon.integration.scaleout;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;

/** Work that was waiting when an installation is upgraded keeps its order. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class QueueUpgradeTest extends StorageIntegrationTestBase {

  private static final String BEFORE = "202612251900";

  @Autowired private JdbcTemplate server;

  @Value("${spring.datasource.url}")
  private String url;

  @Value("${spring.datasource.username}")
  private String username;

  @Value("${spring.datasource.password}")
  private String password;

  @Test
  void waitingWorkKeepsItsOrderAndGetsItsKey() {
    server.execute("CREATE DATABASE upgraded");
    String database = url.replaceFirst("/[^/?]+(\\?|$)", "/upgraded$1");
    var source = new DriverManagerDataSource(database, username, password);
    JdbcTemplate db = new JdbcTemplate(source);
    FluentConfiguration flyway =
        Flyway.configure()
            .dataSource(source)
            .locations("classpath:db/migration/oss")
            .placeholders(Map.of("contentStorageDefaultPath", "/tmp/muxon"));
    flyway.target(BEFORE).load().migrate();
    UUID vm = UUID.randomUUID();
    UUID job = UUID.randomUUID();
    insert(db, "third", "TASK_EVENT", "VM", UUID.randomUUID(), "PENDING", 3, job);
    insert(db, "first", "COMMAND", "VM", vm, "PROCESSING", 1, null);
    insert(db, "second", "ENTITY_EVENT", "SUBNET", vm, "PENDING", 2, null);
    insert(db, "done", "COMMAND", "VM", vm, "COMPLETED", 0, null);

    flyway.target("latest").load().migrate();
    insert(db, "new", "COMMAND", "PROVIDER", vm, "PENDING", 9, null);

    assertEquals(
        List.of("done", "first", "second", "third", "new"),
        db.queryForList("SELECT queue_type FROM orchestrator_queue ORDER BY seq", String.class));
    assertEquals("VM:" + vm, key(db, "first"));
    assertEquals("SUBNET:" + vm, key(db, "second"));
    assertEquals("JOB:" + job, key(db, "third"));
    assertEquals(
        List.of("first"),
        db.queryForList(
            "SELECT queue_type FROM orchestrator_queue WHERE claimed_until <= now()",
            String.class));
  }

  private static String key(JdbcTemplate db, String type) {
    return db.queryForObject(
        "SELECT ordering_key FROM orchestrator_queue WHERE queue_type = ?", String.class, type);
  }

  private static void insert(
      JdbcTemplate db,
      String type,
      String category,
      String entityType,
      UUID entityId,
      String status,
      int minute,
      UUID job) {
    db.update(
        "INSERT INTO orchestrator_queue (id, queue_type, queue_category, entity_type, entity_id,"
            + " status, payload, actor_type, source, created_at)"
            + " VALUES (gen_random_uuid(), ?, ?::queue_category, ?::entity_type, ?,"
            + " ?::queue_status, ?::jsonb, 'SYSTEM', 'test',"
            + " timestamptz '2026-12-01 10:00Z' + make_interval(mins => ?))",
        type,
        category,
        entityType,
        entityId,
        status,
        job == null ? "{}" : "{\"jobId\":\"" + job + "\"}",
        minute);
  }
}
