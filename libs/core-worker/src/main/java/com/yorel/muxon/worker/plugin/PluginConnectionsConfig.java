/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.worker.plugin;

import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.plugins.PluginAuthority;
import com.yorel.muxon.plugins.PluginConnections;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
class PluginConnectionsConfig {

  /** The keys of changes after which a connection is still right. */
  private static final String STATE = "state";

  @Bean
  PluginConnections pluginConnections(
      JdbcTemplate db,
      CacheChanges cacheChanges,
      @Value("${muxon.plugins.circuit-breaker.failure-threshold:5}") int failures,
      @Value("${muxon.plugins.circuit-breaker.cooldown-seconds:30}") int pauseSeconds) {
    PluginConnections connections =
        new PluginConnections(new PluginAuthority(db), failures, Duration.ofSeconds(pauseSeconds));
    cacheChanges.onChange(
        CacheChanges.PLUGINS,
        key -> {
          if (!STATE.equals(key)) {
            connections.reconnect();
          }
        });
    return connections;
  }
}
