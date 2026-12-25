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
package com.yorel.muxon.compose;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Backs up and restores a Compose install with a real Docker, PostgreSQL and volumes. Only the
 * database of the kit is started, under its own project name, so no Muxon images are needed.
 */
@Tag("compose")
class ComposeBackupRestoreTest {

  private final String project = "muxonits" + UUID.randomUUID().toString().substring(0, 8);
  private Path kit;

  @BeforeEach
  void setUp() throws Exception {
    Path root = Path.of("").toAbsolutePath();
    while (!Files.exists(root.resolve("muxon.sh"))) {
      root = root.getParent();
    }
    // Under build/, which every kind of Docker setup can mount.
    Path work = Files.createDirectories(root.resolve("integration-tests/build/compose-its"));
    kit = Files.createTempDirectory(work, "kit");
    for (String top : List.of("muxon.sh", "install.sh", "VERSION", "scripts", "compose")) {
      copy(root.resolve(top), kit.resolve(top));
    }
    Files.deleteIfExists(kit.resolve("compose/.env"));
    sh("./install.sh --render-only --non-interactive --admin-user admin@example.com");
    startDatabase();
  }

  @AfterEach
  void tearDown() throws Exception {
    sh("docker compose -f compose/muxon.yml down -v --remove-orphans");
    sh("docker volume rm -f " + project + "_app_data " + project + "_gateway_data");
  }

  @Test
  void restoreOntoAnEmptyHostBringsEverythingBack() throws Exception {
    sql("create table marker(value text); insert into marker values ('kept')");
    sh(
        "docker volume create --label com.docker.compose.project="
            + project
            + " --label com.docker.compose.volume=app_data "
            + project
            + "_app_data");
    onVolume("echo image-bytes > /data/disk.iso && chown 1000:1000 /data/disk.iso");
    String passphrase = Files.readString(kit.resolve("secrets/muxon-passphrase"));
    sh("./muxon.sh backup -o saved.tar.gz");

    // Lose the whole install: containers, volumes, secrets and settings.
    tearDown();
    sh("rm -rf secrets certs initial-config.yaml compose/.env");
    sh("./muxon.sh restore saved.tar.gz --yes --no-start");

    assertEquals("kept", sql("select value from marker"));
    assertEquals(
        "image-bytes 1000", onVolume("echo $(cat /data/disk.iso) $(stat -c %u /data/disk.iso)"));
    assertEquals(passphrase, Files.readString(kit.resolve("secrets/muxon-passphrase")));
  }

  @Test
  void restoreOverARunningInstallUndoesLaterChanges() throws Exception {
    sql("create table marker(value text); insert into marker values ('before')");
    sh("./muxon.sh backup -o saved.tar.gz");
    sql("update marker set value = 'after'");
    // A database volume that keeps another password than the restored secret.
    sql("alter role muxon password 'changed'");

    sh("./muxon.sh restore saved.tar.gz --yes --no-start");

    assertEquals("before", sql("select value from marker"));
    // Over TCP, so that the password is checked.
    assertEquals(
        "1",
        sh(
            "docker compose -f compose/muxon.yml exec -T postgres sh -c "
                + "'PGPASSWORD=$(cat /run/secrets/muxon-db-password) "
                + "psql -h $(hostname -i) -U muxon -d muxon -tAc \"select 1\"'"));
  }

  private void startDatabase() throws Exception {
    sh("docker compose -f compose/muxon.yml up -d --wait postgres");
  }

  private String sql(String statement) throws Exception {
    return sh(
        "docker compose -f compose/muxon.yml exec -T postgres psql -U muxon -d muxon -qtAc \""
            + statement
            + "\"");
  }

  private String onVolume(String script) throws Exception {
    return sh(
        "docker run --rm -v " + project + "_app_data:/data caddy:2-alpine sh -c '" + script + "'");
  }

  /** Runs a command in the kit and returns what it printed to standard output. */
  private String sh(String command) throws Exception {
    Path errors = kit.resolve("stderr.log");
    ProcessBuilder builder =
        new ProcessBuilder("bash", "-c", command)
            .directory(kit.toFile())
            .redirectError(errors.toFile());
    builder.environment().put("COMPOSE_PROJECT_NAME", project);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), command + "\n" + output + Files.readString(errors));
    return output.strip();
  }

  private static void copy(Path from, Path to) throws IOException {
    List<Path> paths = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(from)) {
      walk.forEach(paths::add);
    }
    for (Path path : paths) {
      Files.copy(path, to.resolve(from.relativize(path)), StandardCopyOption.COPY_ATTRIBUTES);
    }
  }
}
