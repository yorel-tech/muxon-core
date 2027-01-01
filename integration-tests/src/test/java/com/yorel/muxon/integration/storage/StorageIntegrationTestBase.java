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
package com.yorel.muxon.integration.storage;

import org.opentest4j.TestAbortedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A database for the storage tests, which run Core's Spring context inside the test JVM. Flyway
 * migrates it when the context starts. All the classes share one container and one context.
 */
public abstract class StorageIntegrationTestBase {

  private static PostgreSQLContainer<?> postgres;

  private static synchronized PostgreSQLContainer<?> postgres() {
    if (!DockerClientFactory.instance().isDockerAvailable()) {
      throw new TestAbortedException(
          "Docker is not available; skipping SpringBootTest storage integration tests");
    }
    if (postgres == null) {
      postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:18"));
      // Every copy of Core that a test started keeps its connections until the end.
      postgres.setCommand("postgres", "-c", "fsync=off", "-c", "max_connections=400");
      postgres.start(); // Testcontainers, or the job running the tests, removes it afterwards.
    }
    return postgres;
  }

  /** The server answers nothing any more, and its connections stay open, until it goes on. */
  protected static void pauseDatabase() {
    DockerClientFactory.instance().client().pauseContainerCmd(postgres.getContainerId()).exec();
  }

  protected static void resumeDatabase() {
    DockerClientFactory.instance().client().unpauseContainerCmd(postgres.getContainerId()).exec();
  }

  @DynamicPropertySource
  static void datasource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> postgres().getJdbcUrl());
    registry.add("spring.datasource.username", () -> postgres().getUsername());
    registry.add("spring.datasource.password", () -> postgres().getPassword());
    registry.add(
        "muxon.content-libraries.upload-staging-path",
        () -> System.getProperty("java.io.tmpdir") + "/muxon-test-uploads");
  }
}
