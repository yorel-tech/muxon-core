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
package com.yorel.muxon.tests;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jetbrains.annotations.NotNull;
import org.opentest4j.TestAbortedException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

public class MuxonEnvironment {

  // Singleton instance
  private static volatile MuxonEnvironment instance;
  private static final Object lock = new Object();

  // Infrastructure state
  private final AtomicBoolean initialized = new AtomicBoolean(false);
  private CompletableFuture<Void> initializationFuture;

  // Docker and container constants
  private static final String PODMAN_SOCKET_PATH = "unix:///run/user/1000/podman/podman.sock";
  private static final String POSTGRES_IMAGE = "postgres:18";
  private static final String KEYCLOAK_IMAGE = "quay.io/keycloak/keycloak:26.4.0";

  private static final String LDAP_IMAGE = "osixia/openldap:1.5.0";

  // Network aliases
  private static final String POSTGRES_ALIAS = "postgres";
  private static final String KEYCLOAK_ALIAS = "keycloak";
  private static final String CORE_SERVICES_ALIAS = "core-services";

  // Database constants
  private static final String DB_NAME = "muxon";
  private static final String DB_USERNAME = "muxon";
  public static final String DB_PASSWORD = "Infr0n@1234";

  // File paths
  private static final String KEYCLOAK_REALM_PATH =
      "../compose/keycloak/realm-muxon-dev-seeded.json";
  private static final String CONTAINER_REALM_PATH = "/opt/keycloak/data/import/muxon-dev.json";
  private static final String PASSPHRASE_FILE_PATH = "/run/secrets/muxon-passphrase";
  private static final String OIDC_SECRET_FILE_PATH = "/run/secrets/muxon-oidc-secret";
  private static final String DB_PASSWORD_FILE_PATH = "/run/secrets/muxon-db-password";
  private static final String INITIAL_CONFIG_PATH = "src/test/resources/initial-config.yaml";
  private static final String CONTAINER_CONFIG_PATH = "/etc/muxon/initial-config.yaml";

  // Where Core keeps uploaded images. The orchestrator reads them from there to copy them to the
  // hypervisor, so both containers mount one directory.
  private static final String CONTENT_STORE_PATH = "/var/lib/muxon/content-libraries";

  // Image names
  private static final String CORE_SERVICES_IMAGE = "muxon-core-services:test";

  private static final String ORCHESTRATOR_IMAGE = "muxon-orchestrator:test";
  private static final String ORCHESTRATOR_ALIAS = "orchestrator";
  private static final String ORCHESTRATOR_CONFIG_PATH = "/etc/muxon/orchestrator-application.yaml";

  /** They share the queue and one host name, over which Core spreads its requests. */
  private static final int ORCHESTRATORS =
      Integer.parseInt(System.getenv().getOrDefault("MUXON_ITS_ORCHESTRATORS", "1"));

  // Keycloak commands
  private static final String KEYCLOAK_START_CMD = "start-dev";
  private static final String KEYCLOAK_HTTP_PORT = "--http-port=8085";
  private static final String KEYCLOAK_IMPORT_REALM = "--import-realm";
  private static final String KEYCLOAK_ADMIN_USER = "admin";

  // Spring configuration
  private static final String SPRING_CONFIG_LOCATION = "file:/etc/muxon/";

  // Containers (private for encapsulation)
  private Network network;
  private PostgreSQLContainer<?> postgres;
  private GenericContainer<?> keycloak;
  private GenericContainer<?> coreServices;
  private final List<GenericContainer<?>> orchestrators = new ArrayList<>();
  private Path contentStore;

  private MuxonEnvironment() {
    // Private constructor for singleton
  }

  public static MuxonEnvironment getInstance() {
    if (instance == null) {
      synchronized (lock) {
        if (instance == null) {
          instance = new MuxonEnvironment();
        }
      }
    }
    return instance;
  }

  public synchronized void startInfrastructure() throws Exception {
    if (!DockerClientFactory.instance().isDockerAvailable()) {
      throw new TestAbortedException(
          "Docker is not available; skipping container-based integration tests");
    }
    if (initialized.get()) {
      return; // Already initialized
    }

    if (initializationFuture != null && !initializationFuture.isDone()) {
      // Wait for ongoing initialization
      initializationFuture.join();
      return;
    }

    initializationFuture =
        CompletableFuture.runAsync(
            () -> {
              try {
                initializeInfrastructure();
                initialized.set(true);
              } catch (Exception e) {
                throw new RuntimeException("Failed to initialize infrastructure", e);
              }
            });

    // Wait for completion
    initializationFuture.join();
  }

  private void initializeInfrastructure() throws Exception {
    // Create a shared network for all containers (pod-like behavior)
    network = Network.newNetwork();
    contentStore = Files.createTempDirectory("muxon-its-content");

    startPostgres();
    startKeycloak();
    startCoreServices();
    for (int number = 1; number <= ORCHESTRATORS; number++) {
      startOrchestrator(number);
    }
  }

  private void startPostgres() {
    System.out.println("Starting muxon-its-postgres...");
    postgres =
        new PostgreSQLContainer<>(DockerImageName.parse(POSTGRES_IMAGE))
            .withDatabaseName(DB_NAME)
            .withUsername(DB_USERNAME)
            .withPassword(DB_PASSWORD)
            .withNetwork(network)
            .withNetworkAliases(POSTGRES_ALIAS)
            .withCreateContainerCmdModifier(cmd -> cmd.withName("muxon-its-postgres"))
            .waitingFor(
                Wait.forLogMessage(".*database system is ready to accept connections.*", 1)
                    .withStartupTimeout(java.time.Duration.ofMinutes(2)));
    try {
      postgres.start();
      System.out.println("muxon-its-postgres started.");
    } catch (Exception e) {
      System.out.println("Failed to start muxon-its-postgres. Logs:");
      System.out.println(postgres.getLogs());
      throw e;
    }
  }

  private void startKeycloak() {
    System.out.println("Starting muxon-its-keycloak...");
    keycloak =
        new GenericContainer<>(DockerImageName.parse(KEYCLOAK_IMAGE))
            .withCommand(KEYCLOAK_START_CMD, KEYCLOAK_HTTP_PORT, KEYCLOAK_IMPORT_REALM)
            .withEnv(
                Map.of(
                    "KEYCLOAK_ADMIN", KEYCLOAK_ADMIN_USER,
                    "KEYCLOAK_ADMIN_PASSWORD", DB_PASSWORD,
                    "KC_HEALTH_ENABLED", "true",
                    "KC_HOSTNAME", "keycloak",
                    "KC_HOSTNAME_PORT", "8085",
                    "KC_HOSTNAME_STRICT", "false",
                    "KC_HOSTNAME_STRICT_BACKCHANNEL", "false",
                    "MUXON_API_CLIENT_SECRET", "yOLpyss3IYlm2MadOdqAIfCpQne62Jdd"))
            .withExposedPorts(8085)
            .withNetwork(network)
            .withNetworkAliases(KEYCLOAK_ALIAS)
            .withCreateContainerCmdModifier(cmd -> cmd.withName("muxon-its-keycloak"))
            .withFileSystemBind(
                KEYCLOAK_REALM_PATH,
                CONTAINER_REALM_PATH,
                org.testcontainers.containers.BindMode.READ_ONLY)
            .waitingFor(
                Wait.forLogMessage(".*Listening on.*", 1)
                    .withStartupTimeout(java.time.Duration.ofMinutes(5)));
    try {
      keycloak.start();
      System.out.println("muxon-its-keycloak started.");
    } catch (Exception e) {
      System.out.println("Failed to start muxon-its-keycloak. Logs:");
      System.out.println(keycloak.getLogs());
      throw e;
    }
  }

  private void startCoreServices() throws IOException {
    System.out.println("Starting muxon-its-core-services...");
    // Create a temporary file with the passphrase for podman secret simulation
    Path passphraseFile = Files.createTempFile("passphrase", ".txt");
    Files.writeString(passphraseFile, DB_PASSWORD);

    // Create a temporary file with the OIDC secret
    Path oidcSecretFile = Files.createTempFile("oidc-secret", ".txt");
    Files.writeString(oidcSecretFile, "yOLpyss3IYlm2MadOdqAIfCpQne62Jdd");

    // Create a temporary file with the DB password
    Path dbPasswordFile = Files.createTempFile("db-password", ".txt");
    Files.writeString(dbPasswordFile, DB_PASSWORD);

    coreServices =
        new GenericContainer<>(DockerImageName.parse(CORE_SERVICES_IMAGE))
            .withExposedPorts(8080)
            .withNetwork(network)
            .withNetworkAliases(CORE_SERVICES_ALIAS)
            .withCreateContainerCmdModifier(cmd -> cmd.withName("muxon-its-core-services"))
            .withEnv(
                Map.of(
                    "SPRING_CONFIG_LOCATION",
                    SPRING_CONFIG_LOCATION,
                    "SPRING_GRPC_CLIENT_CHANNELS_ORCHESTRATOR_ADDRESS",
                    "dns:///" + ORCHESTRATOR_ALIAS + ":9090"))
            .withFileSystemBind(
                INITIAL_CONFIG_PATH,
                CONTAINER_CONFIG_PATH,
                org.testcontainers.containers.BindMode.READ_ONLY)
            .withFileSystemBind(
                passphraseFile.toString(),
                PASSPHRASE_FILE_PATH,
                org.testcontainers.containers.BindMode.READ_ONLY)
            .withFileSystemBind(
                oidcSecretFile.toString(),
                OIDC_SECRET_FILE_PATH,
                org.testcontainers.containers.BindMode.READ_ONLY)
            .withFileSystemBind(
                dbPasswordFile.toString(),
                DB_PASSWORD_FILE_PATH,
                org.testcontainers.containers.BindMode.READ_ONLY)
            .withFileSystemBind(
                contentStore.toString(),
                CONTENT_STORE_PATH,
                org.testcontainers.containers.BindMode.READ_WRITE)
            .waitingFor(
                Wait.forLogMessage(".*Started CoreServicesApplication.*", 1)
                    .withStartupTimeout(java.time.Duration.ofMinutes(5)));
    try {
      coreServices.start();
      System.out.println("muxon-its-core-services started.");

      // Install curl for testing purposes
      try {
        Container.ExecResult installResult =
            coreServices.execInContainer("apk", "add", "--no-cache", "curl");
        if (installResult.getExitCode() != 0) {
          System.out.println("Failed to install curl: " + installResult.getStderr());
        } else {
          System.out.println("curl installed successfully in core-services container.");
        }
      } catch (Exception e) {
        System.out.println("Exception installing curl: " + e.getMessage());
      }
    } catch (Exception e) {
      System.out.println("Failed to start muxon-its-core-services. Logs:");
      System.out.println(coreServices.getLogs());
      throw e;
    }
  }

  /**
   * The worker that carries out provider and VM jobs. It starts after core-services, whose
   * bootstrap writes its configuration file. No hypervisor is behind it.
   */
  private void startOrchestrator(int number) throws IOException {
    String name = "muxon-its-orchestrator" + (number == 1 ? "" : "-" + number);
    System.out.println("Starting " + name + "...");
    Path config = Files.createTempFile("orchestrator-application", ".yaml");
    coreServices.copyFileFromContainer(ORCHESTRATOR_CONFIG_PATH, config.toString());
    Path passphrase = Files.createTempFile("passphrase", ".txt");
    Files.writeString(passphrase, DB_PASSWORD);

    GenericContainer<?> orchestrator =
        new GenericContainer<>(DockerImageName.parse(ORCHESTRATOR_IMAGE))
            .withNetwork(network)
            .withNetworkAliases(ORCHESTRATOR_ALIAS)
            .withCreateContainerCmdModifier(cmd -> cmd.withName(name))
            .withEnv("JAVA_TOOL_OPTIONS", "-Xmx384m")
            .withCopyFileToContainer(
                MountableFile.forHostPath(config, 0644), ORCHESTRATOR_CONFIG_PATH)
            .withCopyFileToContainer(
                MountableFile.forHostPath(passphrase, 0644), PASSPHRASE_FILE_PATH)
            .withFileSystemBind(
                contentStore.toString(),
                CONTENT_STORE_PATH,
                org.testcontainers.containers.BindMode.READ_WRITE)
            .withCommand("--spring.config.additional-location=file:" + ORCHESTRATOR_CONFIG_PATH)
            .waitingFor(
                Wait.forLogMessage(".*Started OrchestratorApp.*", 1)
                    .withStartupTimeout(java.time.Duration.ofMinutes(5)));
    try {
      orchestrator.start();
      orchestrators.add(orchestrator);
      System.out.println(name + " started.");
    } catch (Exception e) {
      System.out.println("Failed to start " + name + ". Logs:");
      System.out.println(orchestrator.getLogs());
      throw e;
    }
  }

  private GenericContainer<?> directory;

  /**
   * An LDAP server for the tests that connect one, reachable by Keycloak as {@code ldap://ldap}. It
   * starts on first use.
   */
  public synchronized GenericContainer<?> getDirectory() {
    waitForInitialization();
    if (directory == null) {
      GenericContainer<?> ldap =
          new GenericContainer<>(DockerImageName.parse(LDAP_IMAGE))
              .withNetwork(network)
              .withNetworkAliases("ldap")
              .withCreateContainerCmdModifier(cmd -> cmd.withName("muxon-its-ldap"))
              .withEnv(
                  Map.of(
                      "LDAP_ORGANISATION", "Muxon Test",
                      "LDAP_DOMAIN", "muxon.test",
                      "LDAP_ADMIN_PASSWORD", DB_PASSWORD,
                      "LDAP_TLS", "false"))
              // The image starts a temporary server to set itself up, then stops it. Only the one
              // that stays logs this line.
              .waitingFor(
                  Wait.forLogMessage(".*slapd starting.*", 1)
                      .withStartupTimeout(java.time.Duration.ofMinutes(2)));
      ldap.start();
      directory = ldap;
    }
    return directory;
  }

  /** Runs SQL against the test database and returns the output, one unaligned row per line. */
  public String sql(String statement) {
    waitForInitialization();
    try {
      Container.ExecResult result =
          postgres.execInContainer(
              "psql",
              "-U",
              DB_USERNAME,
              "-d",
              DB_NAME,
              "-tA",
              "-v",
              "ON_ERROR_STOP=1",
              "-c",
              statement);
      if (result.getExitCode() != 0) {
        throw new IllegalStateException("SQL failed: " + result.getStderr());
      }
      return result.getStdout().strip();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  public void waitForInitialization() {
    if (!initialized.get()) {
      if (initializationFuture != null) {
        initializationFuture.join(); // Wait for initialization to complete
      } else {
        throw new IllegalStateException(
            "Infrastructure has not been started. Call startInfrastructure() first.");
      }
    }
  }

  public boolean isInitialized() {
    return initialized.get();
  }

  public String getCoreServicesUrl() {
    waitForInitialization();
    return "http://" + coreServices.getHost() + ":" + coreServices.getMappedPort(8080) + "/api/v1";
  }

  public String getKeycloakUrl() {
    waitForInitialization();
    return getKeycloakUrlWithoutInitialization();
  }

  private @NotNull String getKeycloakUrlWithoutInitialization() {
    return "http://" + keycloak.getHost() + ":" + keycloak.getMappedPort(8085);
  }

  public boolean isPostgresRunning() {
    waitForInitialization();
    return postgres != null && postgres.isRunning();
  }

  public boolean isKeycloakRunning() {
    waitForInitialization();
    return keycloak != null && keycloak.isRunning();
  }

  public boolean isCoreServicesRunning() {
    waitForInitialization();
    return coreServices != null && coreServices.isRunning();
  }

  public GenericContainer<?> getCoreServices() {
    waitForInitialization();
    return coreServices;
  }

  public void collectCoreServicesLogs() throws IOException {
    if (coreServices == null) {
      return;
    }
    Path logsDir = Paths.get("logs");
    Files.createDirectories(logsDir);
    String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
    String logFileName = "core-services.log";
    Path logFile = logsDir.resolve(logFileName);
    String logs = coreServices.getLogs();
    Files.writeString(logFile, logs);
    String zipFileName = "core-services-logs-" + timestamp + ".zip";
    Path zipFile = logsDir.resolve(zipFileName);
    try (ZipOutputStream zos =
        new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(zipFile)))) {
      ZipEntry entry = new ZipEntry(logFileName);
      zos.putNextEntry(entry);
      zos.write(logs.getBytes());
      zos.closeEntry();
    }
    System.out.println("Core services logs collected and saved to " + zipFile.toString());
  }

  public void stopInfrastructure() {
    if (directory != null) {
      directory.stop();
      directory = null;
    }
    orchestrators.forEach(GenericContainer::stop);
    orchestrators.clear();
    if (coreServices != null) {
      coreServices.stop();
    }
    if (keycloak != null) {
      keycloak.stop();
    }
    if (postgres != null) {
      postgres.stop();
    }
    if (network != null) {
      network.close();
    }
    initialized.set(false);
  }
}
