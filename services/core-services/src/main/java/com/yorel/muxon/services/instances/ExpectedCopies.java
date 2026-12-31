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
package com.yorel.muxon.services.instances;

import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How many copies of each service, and of the database, this setup should have. The Helm chart sets
 * them, for example {@code core-services=2,orchestrator=2,console-proxy=2,database=3}.
 */
@Component
public class ExpectedCopies {

  public static final String DATABASE = "database";

  /** The services that report. Each has one copy unless the setup says otherwise. */
  private static final Map<String, Integer> ONE_OF_EACH =
      Map.of("core-services", 1, "orchestrator", 1, "console-proxy", 1);

  private final Map<String, Integer> services = new TreeMap<>(ONE_OF_EACH);
  private final int database;

  public ExpectedCopies(@Value("${muxon.instances.expected:}") String setting) {
    int databaseCopies = 1;
    for (String entry : setting.split(",")) {
      if (entry.isBlank()) {
        continue;
      }
      String[] parts = entry.split("=", 2);
      String name = parts[0].trim();
      int copies;
      try {
        copies = Integer.parseInt(parts.length < 2 ? "" : parts[1].trim());
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "muxon.instances.expected must look like core-services=2,database=3: " + setting, e);
      }
      if (DATABASE.equals(name)) {
        databaseCopies = copies;
      } else {
        services.put(name, copies);
      }
    }
    this.database = databaseCopies;
  }

  public Map<String, Integer> services() {
    return services;
  }

  public int database() {
    return database;
  }

  /** Whether this setup should survive the loss of a copy. */
  public boolean severalCopies() {
    return database > 1 || services.values().stream().anyMatch(copies -> copies > 1);
  }
}
