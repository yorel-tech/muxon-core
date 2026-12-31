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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

class ServiceDefaultsTest {

  @Configuration
  static class Service {}

  private static Environment environment(Map<String, Object> configured) {
    SpringApplication application = new SpringApplication(Service.class);
    application.setWebApplicationType(WebApplicationType.NONE);
    String[] arguments =
        configured.entrySet().stream()
            .map(e -> "--" + e.getKey() + "=" + e.getValue())
            .toArray(String[]::new);
    try (var context = application.run(arguments)) {
      return context.getEnvironment();
    }
  }

  @Test
  void everyServiceGetsThem() {
    Environment environment = environment(Map.of());

    assertEquals("60", environment.getProperty(ServiceDefaults.SOCKET_TIMEOUT));
    assertEquals(
        "readinessState,db",
        environment.getProperty("management.endpoint.health.group.readiness.include"));
  }

  @Test
  void theConfigurationWins() {
    Environment environment = environment(Map.of(ServiceDefaults.SOCKET_TIMEOUT, "0"));

    assertEquals("0", environment.getProperty(ServiceDefaults.SOCKET_TIMEOUT));
  }
}
