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
package com.yorel.muxon.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Runs muxon.sh of the Compose kit against a stand-in for the docker command. */
@EnabledOnOs(OS.LINUX)
class ComposeOpsScriptTest {

  /** Records every call. FAKE_FAIL names a word whose presence makes a call fail. */
  private static final String FAKE_DOCKER =
      """
      #!/usr/bin/env bash
      echo "$*" >>"$FAKE_LOG"
      if [[ -n "${FAKE_FAIL:-}" && " $* " == *" $FAKE_FAIL "* ]]; then exit 1; fi
      if [[ -n "${FAKE_FAIL_END:-}" && "$*" == *" $FAKE_FAIL_END" ]]; then exit 1; fi
      case " $* " in
        *" config --images "*) echo registry/core-services:x; echo postgres:18 ;;
        *" ps -q --status running core-services "*) echo abc ;;
        *" pg_dump "*) echo "dump of ${@: -1}" ;;
        *" --entrypoint tar "*) echo volume-bytes ;;
        *" run --rm -i "* | *" psql "* | *" pg_restore "*) cat >/dev/null ;;
      esac
      exit 0
      """;

  @TempDir Path temp;
  private Path kit;
  private Path log;

  private record Result(int status, String output) {}

  @BeforeEach
  void setUp() throws Exception {
    kit = temp.resolve("kit");
    log = temp.resolve("docker.log");
    createKit(kit);
    Path bin = Files.createDirectories(temp.resolve("bin"));
    Path docker = Files.writeString(bin.resolve("docker"), FAKE_DOCKER);
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    install(kit, "1.2.0", "internal", "passphrase-one");
  }

  @Test
  void backupHoldsDatabasesSecretsSettingsAndVolumes() throws Exception {
    Result result = run(kit, Map.of(), "backup", "-o", "full.tar.gz");

    assertEquals(0, result.status(), result.output());
    Path archive = temp.resolve("full.tar.gz");
    String entries = exec(temp, "tar", "-tzf", archive.toString()).output();
    for (String entry :
        List.of("db/muxon.dump", "db/keycloak.dump", "files.tar", "volumes/app_data.tar")) {
      assertTrue(entries.contains(entry), entries);
    }
    assertEquals("rw-------", permissions(archive));
    String manifest = exec(temp, "tar", "-xzOf", archive.toString(), "./manifest").output();
    assertTrue(manifest.contains("version=1.2.0"), manifest);
    assertTrue(manifest.contains("database=bundled"), manifest);
    assertTrue(noWorkFilesIn(temp));
  }

  @Test
  void backupCanLeaveOutUploadedContent() throws Exception {
    Result result = run(kit, Map.of(), "backup", "-o", "small.tar.gz", "--skip-content");

    assertEquals(0, result.status(), result.output());
    String entries = exec(temp, "tar", "-tzf", "small.tar.gz").output();
    assertFalse(entries.contains("app_data"), entries);
    assertTrue(entries.contains("volumes/gateway_data.tar"), entries);
  }

  @Test
  void backupOfAnExternalDatabaseMustBeAskedFor() throws Exception {
    install(kit, "1.2.0", "", "passphrase-one");

    Result refused = run(kit, Map.of(), "backup", "-o", "external.tar.gz");
    assertNotEquals(0, refused.status());
    assertTrue(refused.output().contains("--without-database"), refused.output());
    assertFalse(Files.exists(temp.resolve("external.tar.gz")));

    Result accepted = run(kit, Map.of(), "backup", "-o", "external.tar.gz", "--without-database");
    assertEquals(0, accepted.status(), accepted.output());
    assertFalse(dockerCalls().contains("pg_dump"));
  }

  @Test
  void backupWithStopRestartsOnlyWhatWasRunning() throws Exception {
    Result result = run(kit, Map.of(), "backup", "-o", "quiet.tar.gz", "--stop");

    assertEquals(0, result.status(), result.output());
    String calls = dockerCalls();
    assertTrue(calls.contains("stop core-services\n"), calls);
    assertTrue(calls.contains("start core-services\n"), calls);
  }

  @Test
  void failedBackupRestartsServicesAndLeavesNoArchive() throws Exception {
    Result result =
        run(kit, Map.of("FAKE_FAIL", "pg_dump"), "backup", "-o", "bad.tar.gz", "--stop");

    assertNotEquals(0, result.status());
    assertTrue(dockerCalls().contains("start core-services\n"));
    assertFalse(Files.exists(temp.resolve("bad.tar.gz")));
    assertTrue(noWorkFilesIn(temp));
  }

  @Test
  void restoreBringsBackSecretsAndSettings() throws Exception {
    assertEquals(0, run(kit, Map.of(), "backup", "-o", "b.tar.gz").status());
    install(kit, "1.3.0", "internal", "passphrase-two");
    Path overlay = Files.writeString(kit.resolve("compose/enterprise.yml"), "services: {}\n");

    Result result = run(kit, Map.of(), "restore", "b.tar.gz", "--yes", "--no-start");

    assertEquals(0, result.status(), result.output());
    assertEquals("passphrase-one", Files.readString(kit.resolve("secrets/muxon-passphrase")));
    assertTrue(Files.readString(kit.resolve("compose/.env")).contains("MUXON_VERSION=1.2.0"));
    assertFalse(Files.exists(overlay), "a Core backup must not keep the Enterprise overlay");
    try (Stream<Path> saved = Files.list(kit.resolve("backups"))) {
      assertTrue(saved.anyMatch(p -> p.getFileName().toString().contains("before-restore")));
    }
    assertTrue(dockerCalls().contains("DROP DATABASE IF EXISTS muxon WITH (FORCE)"));
  }

  @Test
  void restoreNeedsConfirmation() throws Exception {
    assertEquals(0, run(kit, Map.of(), "backup", "-o", "b.tar.gz").status());
    Files.writeString(log, "");

    Result result = run(kit, Map.of(), "restore", "b.tar.gz");

    assertNotEquals(0, result.status());
    assertFalse(dockerCalls().contains(" down"), dockerCalls());
  }

  @Test
  void restoreRejectsADamagedBackupBeforeChangingAnything() throws Exception {
    assertEquals(0, run(kit, Map.of(), "backup", "-o", "b.tar.gz").status());
    Path unpacked = Files.createDirectories(temp.resolve("unpacked"));
    exec(unpacked, "tar", "-xzf", "../b.tar.gz");
    Files.writeString(unpacked.resolve("db/muxon.dump"), "tampered");
    exec(unpacked, "tar", "-czf", "../damaged.tar.gz", ".");
    Files.writeString(log, "");

    Result result = run(kit, Map.of(), "restore", "damaged.tar.gz", "--yes", "--no-safety-backup");

    assertNotEquals(0, result.status());
    assertTrue(result.output().contains("damaged"), result.output());
    assertFalse(dockerCalls().contains(" down"), dockerCalls());
  }

  @Test
  void upgradeBacksUpThenSetsTheNewVersion() throws Exception {
    Result result = run(kit, Map.of(), "upgrade", "--version", "1.10.0", "--skip-health");

    assertEquals(0, result.status(), result.output());
    assertTrue(Files.readString(kit.resolve("compose/.env")).contains("MUXON_VERSION=1.10.0"));
    String calls = dockerCalls();
    assertTrue(calls.indexOf("pull -q") < calls.indexOf("pg_dump"), calls);
    assertTrue(calls.indexOf("pg_dump") < calls.indexOf(" up -d\n"), calls);
  }

  @Test
  void upgradeChangesNothingWhenAnImageCannotBeFetched() throws Exception {
    Result result = run(kit, Map.of("FAKE_FAIL", "postgres:18"), "upgrade", "--version", "1.3.0");

    assertNotEquals(0, result.status());
    assertTrue(Files.readString(kit.resolve("compose/.env")).contains("MUXON_VERSION=1.2.0"));
    assertFalse(dockerCalls().contains("pg_dump"));
  }

  @Test
  void upgradeRefusesAnOlderVersion() throws Exception {
    Result result = run(kit, Map.of(), "upgrade", "--version", "1.1.9");

    assertNotEquals(0, result.status());
    assertTrue(result.output().contains("older"), result.output());
    assertFalse(dockerCalls().contains("pull"), dockerCalls());
  }

  @Test
  void failedUpgradeSaysHowToGoBack() throws Exception {
    // Starting the whole stack fails; starting only the database for the backup still works.
    Result result = run(kit, Map.of("FAKE_FAIL_END", "up -d"), "upgrade", "--version", "1.3.0");

    assertNotEquals(0, result.status());
    assertTrue(result.output().contains("./muxon.sh restore "), result.output());
  }

  @Test
  void upgradeFromAnOlderKitCarriesTheInstallOver() throws Exception {
    Path newKit = temp.resolve("new-kit");
    createKit(newKit);

    Result result = run(newKit, Map.of(), "upgrade", "--from", "kit", "--skip-health");

    assertEquals(0, result.status(), result.output());
    assertEquals("passphrase-one", Files.readString(newKit.resolve("secrets/muxon-passphrase")));
    assertTrue(Files.readString(newKit.resolve("compose/.env")).contains("MUXON_VERSION=2.0.0"));
    assertTrue(Files.readString(kit.resolve("compose/.env")).contains("MUXON_VERSION=1.2.0"));
  }

  @Test
  void upgradeDoesNotOverwriteAnotherInstall() throws Exception {
    Path newKit = temp.resolve("new-kit");
    createKit(newKit);
    install(newKit, "2.0.0", "internal", "someone-else");

    Result result = run(newKit, Map.of(), "upgrade", "--from", "kit");

    assertNotEquals(0, result.status());
    assertEquals("someone-else", Files.readString(newKit.resolve("secrets/muxon-passphrase")));
  }

  private static void createKit(Path dir) throws IOException {
    Path root = Path.of("").toAbsolutePath();
    while (!Files.exists(root.resolve("muxon.sh"))) {
      root = root.getParent();
    }
    for (String file :
        List.of("muxon.sh", "install.sh", "scripts/create-secrets.sh", "compose/muxon.yml")) {
      Path target = dir.resolve(file);
      Files.createDirectories(target.getParent());
      Files.copy(root.resolve(file), target);
      Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwx------"));
    }
    Files.writeString(dir.resolve("VERSION"), "2.0.0\n");
  }

  private static void install(Path dir, String version, String profiles, String passphrase)
      throws IOException {
    Files.createDirectories(dir.resolve("secrets"));
    Files.createDirectories(dir.resolve("certs"));
    Files.writeString(dir.resolve("secrets/muxon-passphrase"), passphrase);
    Files.writeString(dir.resolve("secrets/muxon-db-password"), "db-password");
    Files.writeString(dir.resolve("initial-config.yaml"), "instance: test\n");
    Files.writeString(
        dir.resolve("compose/.env"),
        "COMPOSE_PROFILES=" + profiles + "\nMUXON_VERSION=" + version + "\n");
  }

  private Result run(Path dir, Map<String, String> env, String... args) {
    List<String> command = new ArrayList<>(List.of("bash", dir.resolve("muxon.sh").toString()));
    command.addAll(List.of(args));
    Map<String, String> all = new HashMap<>(env);
    all.put("PATH", temp.resolve("bin") + ":" + System.getenv("PATH"));
    all.put("FAKE_LOG", log.toString());
    return exec(temp, all, command);
  }

  private static Result exec(Path dir, String... command) {
    return exec(dir, Map.of(), List.of(command));
  }

  private static Result exec(Path dir, Map<String, String> env, List<String> command) {
    try {
      ProcessBuilder builder =
          new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
      builder.environment().putAll(env);
      Process process = builder.start();
      process.getOutputStream().close();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return new Result(process.waitFor(), output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private String dockerCalls() throws IOException {
    return Files.exists(log) ? Files.readString(log) : "";
  }

  private static String permissions(Path file) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
  }

  private static boolean noWorkFilesIn(Path dir) throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      return files
          .map(p -> p.getFileName().toString())
          .noneMatch(n -> n.startsWith(".muxon-work") || n.endsWith(".partial"));
    }
  }
}
