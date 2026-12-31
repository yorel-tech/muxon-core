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

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.core.env.Environment;

/** An orchestrator in a process of its own, which a test can stop, freeze or kill. */
final class OrchestratorProcess implements AutoCloseable {

  /** Short, so that tests need not wait long until the work of a dead worker is taken over. */
  static final Duration CLAIM_TIMEOUT = Duration.ofSeconds(6);

  private final Process process;
  private final Path log;
  private final int port;

  /**
   * @param database the environment of the test's own Spring context, whose database it shares
   * @param settings settings to add or replace, as {@code name=value}
   */
  OrchestratorProcess(Environment database, String... settings) {
    try {
      log = Files.createTempFile("orchestrator", ".log");
      port = freePort();
      List<String> command =
          new ArrayList<>(
              List.of(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-Xmx384m",
                  "-XX:TieredStopAtLevel=1",
                  "-jar",
                  jar().toString()));
      Stream.concat(
              Stream.of(
                  "spring.datasource.url=" + database.getProperty("spring.datasource.url"),
                  "spring.datasource.username="
                      + database.getProperty("spring.datasource.username"),
                  "spring.datasource.password="
                      + database.getProperty("spring.datasource.password"),
                  "spring.grpc.server.port=" + port,
                  "logging.file.name=" + log + ".file",
                  "muxon.instanceName=" + database.getProperty("muxon.instanceName", "local"),
                  "muxon.instanceId=" + database.getProperty("muxon.instanceId", "1"),
                  "muxon.worker.poll-delay-ms=200",
                  "muxon.worker.claim-timeout-seconds=" + CLAIM_TIMEOUT.toSeconds()),
              Stream.of(settings))
          .collect(
              Collectors.toMap(
                  setting -> setting.substring(0, setting.indexOf('=')),
                  setting -> "--" + setting,
                  (ours, theirs) -> theirs))
          .values()
          .forEach(command::add);
      process =
          new ProcessBuilder(command)
              .directory(Files.createTempDirectory("orchestrator").toFile())
              .redirectErrorStream(true)
              .redirectOutput(log.toFile())
              .start();
    } catch (IOException e) {
      throw new IllegalStateException("Could not start an orchestrator", e);
    }
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static Path jar() throws IOException {
    try (Stream<Path> jars = Files.list(Path.of(System.getProperty("muxon.orchestrator.libs")))) {
      return jars.filter(jar -> !jar.toString().endsWith("-plain.jar"))
          .filter(jar -> jar.toString().endsWith(".jar"))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException("Build :services:orchestrator:bootJar"));
    }
  }

  OrchestratorProcess awaitStart() {
    Waiting.until(
        "the orchestrator to start",
        Duration.ofMinutes(2),
        () -> log().contains("Started OrchestratorApp") || !process.isAlive(),
        this::log);
    if (!process.isAlive()) {
      throw new IllegalStateException("The orchestrator did not start:\n" + log());
    }
    return this;
  }

  int port() {
    return port;
  }

  String log() {
    try {
      return Files.readString(log);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  boolean isAlive() {
    return process.isAlive();
  }

  /** Ends the process at once, as a power cut would. */
  void kill() {
    process.destroyForcibly();
    awaitExit();
  }

  /** Asks the process to stop, as {@code docker stop} and Kubernetes do. */
  void stop() {
    process.destroy();
  }

  void awaitExit() {
    try {
      if (!process.waitFor(2, TimeUnit.MINUTES)) {
        throw new IllegalStateException("The orchestrator does not end");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  void freeze() {
    signal("STOP");
  }

  void thaw() {
    signal("CONT");
  }

  private void signal(String name) {
    try {
      int exit = new ProcessBuilder("kill", "-" + name, "" + process.pid()).start().waitFor();
      if (exit != 0) {
        throw new IllegalStateException("kill -" + name + " failed");
      }
    } catch (IOException e) {
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    process.destroyForcibly();
  }
}
