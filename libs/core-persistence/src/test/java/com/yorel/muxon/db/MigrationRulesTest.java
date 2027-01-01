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
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * During an upgrade, the release before still runs on the new database. A migration must not take
 * away what it uses. See "Database changes" in AGENTS.md.
 */
class MigrationRulesTest {
  private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration/oss");

  /** The last migration from before several servers were supported. */
  private static final String RULE_STARTS_AFTER = "V202701010200";

  private static final Pattern COMMENT = Pattern.compile("--[^\n]*|/\\*.*?\\*/", Pattern.DOTALL);
  private static final Pattern STRING = Pattern.compile("'(?:[^']|'')*'");
  private static final Pattern EXCEPTION =
      Pattern.compile("^-- Unused since \\S+: \\S.*$", Pattern.MULTILINE);
  private static final Pattern REMOVES =
      Pattern.compile(
          "\\bdrop\\s+(table|view|materialized\\s+view|column|type|schema)\\b"
              + "|\\brename\\s+(to|column)\\b|\\brename\\s+\\w+\\s+to\\b"
              + "|\\bset\\s+not\\s+null\\b"
              + "|\\balter\\s+(column\\s+)?\\S+\\s+(set\\s+data\\s+)?type\\b"
              + "|\\balter\\s+(column\\s+)?\\S+\\s+drop\\s+default\\b",
          Pattern.CASE_INSENSITIVE);
  // In ALTER TABLE, up to the next change of the same statement.
  private static final Pattern ADDS_COLUMN =
      Pattern.compile(
          "\\badd\\s+column\\b[^;]*?(?=\\badd\\b|\\balter\\b|\\bdrop\\b|;|$)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern NOT_NULL =
      Pattern.compile("\\bnot\\s+null\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern HAS_VALUE =
      Pattern.compile("\\b(default|generated)\\b", Pattern.CASE_INSENSITIVE);

  @Test
  void newMigrationsWorkWithTheReleaseBefore() throws IOException {
    List<String> problems = new ArrayList<>();
    int seen = 0;
    try (Stream<Path> files = Files.list(MIGRATIONS)) {
      for (Path file : files.sorted().toList()) {
        seen++;
        String name = file.getFileName().toString();
        if (name.compareTo(RULE_STARTS_AFTER + "~") < 0) {
          continue;
        }
        breaks(Files.readString(file)).forEach(found -> problems.add(name + ": " + found));
      }
    }
    assertFalse(seen == 0, "no migrations in " + MIGRATIONS.toAbsolutePath());
    assertEquals(
        List.of(),
        problems,
        "These changes break the release before, which still runs during an upgrade. See \"Database"
            + " changes\" in AGENTS.md");
  }

  @Test
  void changesThatBreakTheReleaseBeforeAreFound() {
    for (String sql :
        List.of(
            "DROP TABLE vms;",
            "alter table vms drop column name;",
            "ALTER TABLE vms RENAME COLUMN name TO title;",
            "ALTER TABLE vms RENAME name TO title;",
            "ALTER TABLE vms RENAME TO machines;",
            "ALTER TABLE vms ALTER COLUMN name SET NOT NULL;",
            "ALTER TABLE vms ALTER COLUMN name TYPE INTEGER;",
            "ALTER TABLE vms ADD COLUMN a TEXT DEFAULT '', ADD COLUMN b TEXT NOT NULL;")) {
      assertEquals(1, breaks(sql).size(), sql);
    }
  }

  @Test
  void otherChangesAreAllowed() {
    for (String sql :
        List.of(
            "CREATE TABLE a (id UUID NOT NULL);",
            "ALTER TABLE vms ADD COLUMN note TEXT;",
            "ALTER TABLE vms ADD COLUMN tags TEXT[] NOT NULL DEFAULT '{}';",
            "ALTER TABLE vms DROP CONSTRAINT vms_name_key;",
            "DROP INDEX idx_vms;",
            "-- does not DROP TABLE vms\nSELECT 1;",
            "COMMENT ON TABLE vms IS 'never drop table';",
            "-- Unused since 1.2: the services read vm_titles\nDROP TABLE titles;")) {
      assertEquals(List.of(), breaks(sql), sql);
    }
  }

  private static List<String> breaks(String sql) {
    if (EXCEPTION.matcher(sql).find()) {
      return List.of();
    }
    String code = STRING.matcher(COMMENT.matcher(sql).replaceAll(" ")).replaceAll("''");
    List<String> found = new ArrayList<>();
    REMOVES.matcher(code).results().forEach(match -> found.add(match.group()));
    ADDS_COLUMN
        .matcher(code)
        .results()
        .map(match -> match.group().strip())
        .filter(add -> NOT_NULL.matcher(add).find() && !HAS_VALUE.matcher(add).find())
        .forEach(add -> found.add(add + " (needs a default)"));
    return found;
  }
}
