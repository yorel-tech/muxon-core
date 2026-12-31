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

import com.yorel.muxon.CoreServicesApplication;
import java.util.stream.Stream;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

/** Another copy of Core, on the database and the folders of the test's own one. */
final class SecondCore implements AutoCloseable {

  private final ConfigurableApplicationContext context;

  SecondCore(Environment first) {
    Stream<String> shared =
        Stream.of(
                "spring.datasource.url",
                "spring.datasource.username",
                "spring.datasource.password",
                "muxon.content-libraries.upload-staging-path")
            .map(name -> name + "=" + first.getProperty(name));
    Stream<String> own =
        Stream.of(
            "server.port=0", "spring.task.scheduling.enabled=false", "spring.jmx.enabled=false");
    context =
        new SpringApplicationBuilder(CoreServicesApplication.class)
            .profiles("test")
            .run(Stream.concat(shared, own).map(s -> "--" + s).toArray(String[]::new));
  }

  <T> T bean(Class<T> type) {
    return context.getBean(type);
  }

  int port() {
    return Integer.parseInt(context.getEnvironment().getProperty("local.server.port"));
  }

  @Override
  public void close() {
    context.close();
  }
}
