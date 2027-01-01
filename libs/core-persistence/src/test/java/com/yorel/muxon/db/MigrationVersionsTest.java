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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Two branches can choose the same version, which Git merges without a conflict. Flyway then
 * refuses to start.
 */
class MigrationVersionsTest {

  @Test
  void everyMigrationHasAVersionOfItsOwn() throws IOException {
    try (Stream<Path> files = Files.list(Path.of("src/main/resources/db/migration/oss"))) {
      var byVersion =
          files
              .map(file -> file.getFileName().toString())
              .filter(name -> name.startsWith("V"))
              .collect(Collectors.groupingBy(name -> name.substring(0, name.indexOf("__"))));

      assertEquals(
          List.of(), byVersion.values().stream().filter(names -> names.size() > 1).toList());
    }
  }
}
