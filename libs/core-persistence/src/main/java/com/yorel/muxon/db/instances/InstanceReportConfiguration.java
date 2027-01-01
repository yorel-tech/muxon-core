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
package com.yorel.muxon.db.instances;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

/** Makes every process that says which service it is report that it runs. */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnBean(ServiceIdentity.class)
public class InstanceReportConfiguration {

  @Bean
  public InstanceReporter instanceReporter(
      DataSource dataSource,
      ServiceIdentity identity,
      @Value("${muxon.server:}") String server,
      @Value("${muxon.version:unknown}") String version,
      @Value("${muxon.instances.report-interval:15s}") Duration interval) {
    JdbcTemplate db = new JdbcTemplate(dataSource);
    db.setQueryTimeout(10);
    String host = hostName();
    return new InstanceReporter(
        db, identity.service(), host, server.isBlank() ? host : server, version, interval);
  }

  /** In a container, the name of the container or pod. */
  private static String hostName() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "unknown";
    }
  }
}
