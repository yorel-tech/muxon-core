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

import com.yorel.muxon.db.ServiceDefaults;
import com.yorel.muxon.initializer.config.BootstrapConfig;
import com.yorel.muxon.initializer.service.CoreInitializerService;
import com.yorel.muxon.initializer.service.DatabaseWait;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@SpringBootApplication
@ComponentScan(basePackages = {"com.yorel.muxon.initializer"})
@EntityScan(basePackages = "com.yorel.muxon.db.model")
@EnableJpaRepositories(basePackages = "com.yorel.muxon.db.repository")
public class BootstrapApplication implements CommandLineRunner {

  /** Long enough for the images, the database, Keycloak and the migrations of a first install. */
  private static final Duration CONFIG_ONLY_WAIT = Duration.ofMinutes(15);

  @Autowired private CoreInitializerService coreInitializerService;

  public static void main(String[] args) throws IOException {
    String configPath = null;
    String outputFolder = null;
    String passphrasePath = null;
    String oidcSecretPath = null;
    String dbPasswordPath = null;
    boolean configOnly = false;
    Duration wait = null;

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--initial-config":
          if (i + 1 < args.length) {
            configPath = args[++i];
          } else {
            System.out.println("Missing value for --initial-config");
            printUsageAndExit();
          }
          break;
        case "--output-folder":
          if (i + 1 < args.length) {
            outputFolder = args[++i];
          } else {
            System.out.println("Missing value for --output-folder");
            printUsageAndExit();
          }
          break;
        case "--muxon-passphrase":
          if (i + 1 < args.length) {
            passphrasePath = args[++i];
          } else {
            System.out.println("Missing value for --muxon-passphrase");
            printUsageAndExit();
          }
          break;
        case "--muxon-oidc-secret":
          if (i + 1 < args.length) {
            oidcSecretPath = args[++i];
          } else {
            System.out.println("Missing value for --muxon-oidc-secret");
            printUsageAndExit();
          }
          break;
        case "--muxon-db-password":
          if (i + 1 < args.length) {
            dbPasswordPath = args[++i];
          } else {
            System.out.println("Missing value for --muxon-db-password");
            printUsageAndExit();
          }
          break;
        case "--config-only":
          configOnly = true;
          break;
        case "--wait-seconds":
          if (i + 1 < args.length) {
            wait = Duration.ofSeconds(Long.parseLong(args[++i]));
          } else {
            System.out.println("Missing value for --wait-seconds");
            printUsageAndExit();
          }
          break;
        default:
          System.out.println("Unknown argument: " + args[i]);
          printUsageAndExit();
      }
    }

    if (configPath == null
        || outputFolder == null
        || passphrasePath == null
        || (oidcSecretPath == null && !configOnly)
        || dbPasswordPath == null) {
      System.out.println("All arguments are required:");
      printUsageAndExit();
    }

    BootstrapConfig config;
    try {
      config = CoreInitializerService.loadConfig(configPath);
    } catch (Exception e) {
      System.err.println("Failed to load initial config: " + e.getMessage());
      System.exit(1);
      return;
    }

    String dbPassword = Files.readString(Paths.get(dbPasswordPath)).trim();

    if (configOnly) {
      try {
        DatabaseWait.untilMigrated(config, dbPassword, wait != null ? wait : CONFIG_ONLY_WAIT);
        new CoreInitializerService()
            .writeServiceConfigs(configPath, outputFolder, passphrasePath, dbPasswordPath);
      } catch (Exception e) {
        System.err.println("Failed to write the service configuration: " + e.getMessage());
        System.exit(1);
      }
      return;
    }
    if (wait != null) {
      try {
        DatabaseWait.untilReachable(config, dbPassword, wait);
      } catch (Exception e) {
        System.err.println(e.getMessage());
        System.exit(1);
      }
    }

    // Set system properties for Spring Boot DataSource configuration
    System.setProperty("spring.datasource.url", config.getMuxon().getDatasource().getUrl());
    System.setProperty(
        "spring.datasource.username", config.getMuxon().getDatasource().getUsername());
    System.setProperty("spring.datasource.password", dbPassword);
    System.setProperty(
        "spring.datasource.driver-class-name",
        config.getMuxon().getDatasource().getDriverClassName());

    // A migration can take longer than the services may wait for an answer.
    System.setProperty(ServiceDefaults.SOCKET_TIMEOUT, "0");

    // Disable web application type since we don't need a web server
    System.setProperty("spring.main.web-application-type", "none");

    // Start Spring Boot application with arguments
    SpringApplication app = new SpringApplication(BootstrapApplication.class);
    app.run(
        "--configPath=" + configPath,
        "--outputFolder=" + outputFolder,
        "--passphrasePath=" + passphrasePath,
        "--oidcSecretPath=" + oidcSecretPath,
        "--dbPasswordPath=" + dbPasswordPath);
  }

  private static void printUsageAndExit() {
    System.out.println(
        "Usage: java -jar muxon-initializer.jar --initial-config <path> --output-folder <path> --muxon-passphrase <path> --muxon-oidc-secret <path>"
            + " --muxon-db-password <path> [--wait-seconds <n>] [--config-only]");
    System.out.println(
        "--config-only waits until another run has migrated the database, and then only writes the configuration files. It does not need --muxon-oidc-secret.");
    System.exit(1);
  }

  @Override
  public void run(String... args) throws Exception {
    System.out.println("Starting bootstrap initialization");

    // Parse arguments from the command line args passed to run
    String configPath = null;
    String outputFolder = null;
    String passphrasePath = null;
    String oidcSecretPath = null;
    String dbPasswordPath = null;

    for (String arg : args) {
      if (arg.startsWith("--configPath=")) {
        configPath = arg.substring("--configPath=".length());
      } else if (arg.startsWith("--outputFolder=")) {
        outputFolder = arg.substring("--outputFolder=".length());
      } else if (arg.startsWith("--passphrasePath=")) {
        passphrasePath = arg.substring("--passphrasePath=".length());
      } else if (arg.startsWith("--oidcSecretPath=")) {
        oidcSecretPath = arg.substring("--oidcSecretPath=".length());
      } else if (arg.startsWith("--dbPasswordPath=")) {
        dbPasswordPath = arg.substring("--dbPasswordPath=".length());
      }
    }

    if (configPath == null
        || outputFolder == null
        || passphrasePath == null
        || oidcSecretPath == null
        || dbPasswordPath == null) {
      throw new IllegalArgumentException(
          "Missing required arguments: configPath, outputFolder, passphrasePath, oidcSecretPath, dbPasswordPath");
    }

    boolean lockAcquired = false;
    try {
      lockAcquired = coreInitializerService.acquireLock();
      if (!lockAcquired) {
        throw new RuntimeException("Failed to acquire bootstrap advisory lock within timeout");
      }

      coreInitializerService.performOssInitialization(
          configPath, outputFolder, passphrasePath, oidcSecretPath, dbPasswordPath);
      System.out.println("Bootstrap initialization completed");

    } catch (Exception e) {
      System.err.println("Error during bootstrap initialization:" + e.getMessage());
      throw e;
    } finally {
      if (lockAcquired) {
        coreInitializerService.releaseLock();
      }
    }
    System.exit(0);
  }
}
