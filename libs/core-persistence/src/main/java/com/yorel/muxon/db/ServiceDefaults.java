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
package com.yorel.muxon.db;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Settings that every service with a database needs. They are here rather than in the configuration
 * files, because those are written when Muxon is installed and an upgrade does not change them.
 * Anything else that sets one of these properties wins.
 */
public class ServiceDefaults implements EnvironmentPostProcessor {

  /** Without limits, a thread waits for many minutes for a database server that is gone. */
  public static final String SOCKET_TIMEOUT =
      "spring.datasource.hikari.data-source-properties.socketTimeout";

  private static final Map<String, Object> DEFAULTS =
      Map.of(
          "spring.datasource.hikari.data-source-properties.connectTimeout",
          "5",
          SOCKET_TIMEOUT,
          "60",
          "spring.datasource.hikari.data-source-properties.tcpKeepAlive",
          "true",
          // Ready means that the service reaches the database.
          "management.endpoint.health.probes.enabled",
          "true",
          "management.endpoint.health.group.readiness.include",
          "readinessState,db",
          "spring.grpc.server.health.actuator.health-indicator-paths",
          "db",
          "server.shutdown",
          "graceful");

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    environment
        .getPropertySources()
        .addLast(new MapPropertySource("muxonServiceDefaults", DEFAULTS));
  }
}
