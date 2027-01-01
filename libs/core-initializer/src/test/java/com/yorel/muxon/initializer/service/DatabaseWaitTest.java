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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.common.EncryptionUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A pod waits for the database, and writes its settings without changing the database. */
class DatabaseWaitTest {

  private static final Duration PAUSE = Duration.ofMillis(1);

  @TempDir Path directory;

  @Test
  void waitsThroughErrorsUntilItIsReady() {
    AtomicInteger asked = new AtomicInteger();

    assertDoesNotThrow(
        () ->
            DatabaseWait.until(
                "a test",
                Duration.ofSeconds(10),
                PAUSE,
                () -> {
                  if (asked.incrementAndGet() == 1) {
                    throw new SQLException("Connection refused");
                  }
                  return asked.get() == 3;
                }));

    assertEquals(3, asked.get());
  }

  @Test
  void saysWhyItGaveUp() {
    var gaveUp =
        assertThrows(
            IllegalStateException.class,
            () ->
                DatabaseWait.until(
                    "the database",
                    Duration.ofMillis(5),
                    PAUSE,
                    () -> {
                      throw new SQLException("Connection refused");
                    }));

    assertEquals("Waited 0 seconds for the database: Connection refused", gaveUp.getMessage());
  }

  /** The address in the settings has no database, so this also proves that none is needed. */
  @Test
  void writesTheSettingsOfEveryServiceWithoutADatabase() throws IOException {
    Path config = directory.resolve("initial-config.yaml");
    Files.writeString(
        config,
        """
        muxon:
          instanceName: "test"
          instanceId: 7
          datasource:
            url: jdbc:postgresql://nowhere.invalid:5432/muxon
            username: muxon
            driver-class-name: org.postgresql.Driver
        """);
    Path passphrase = Files.writeString(directory.resolve("passphrase"), "secret words\n");
    Path password = Files.writeString(directory.resolve("password"), "db-password\n");
    Path output = directory.resolve("out");

    new CoreInitializerService()
        .writeServiceConfigs(
            config.toString(), output.toString(), passphrase.toString(), password.toString());

    for (String service : new String[] {"core-services", "orchestrator", "console-proxy"}) {
      String written = Files.readString(output.resolve(service + "-application.yaml"));
      assertTrue(written.contains("jdbc:postgresql://nowhere.invalid:5432/muxon"), written);
      assertTrue(!written.contains("db-password"), "The password is encrypted");
      String encrypted = written.replaceAll("(?s).*\\n    password: \"?([^\"\\n]+).*", "$1");
      assertEquals("db-password", EncryptionUtil.decrypt(encrypted));
    }
  }
}
