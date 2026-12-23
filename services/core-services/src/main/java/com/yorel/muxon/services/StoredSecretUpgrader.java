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
package com.yorel.muxon.services;

import com.yorel.muxon.common.EncryptionUtil;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Rewrites secrets that an earlier version stored as plain text or with AES-ECB, so they do not
 * stay in the database until someone happens to edit them.
 *
 * <p>Each update applies only if the row still holds the value that was read, so it cannot undo a
 * change made at the same time. A value that cannot be read is logged and left alone.
 */
@Component
public class StoredSecretUpgrader implements ApplicationRunner {

  private static final Logger logger = LoggerFactory.getLogger(StoredSecretUpgrader.class);
  private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE =
      new TypeReference<>() {};
  private static final List<String> IDENTITY_PROVIDER_SECRETS =
      List.of("clientSecret", "privateKey");

  private final JdbcTemplate jdbcTemplate;
  private final CustomizationSecretService customizationSecretService;
  private final ObjectMapper mapper = new ObjectMapper();

  public StoredSecretUpgrader(
      JdbcTemplate jdbcTemplate, CustomizationSecretService customizationSecretService) {
    this.jdbcTemplate = jdbcTemplate;
    this.customizationSecretService = customizationSecretService;
  }

  @Override
  public void run(ApplicationArguments args) {
    // Provider and node credentials were plain text; the other secrets were AES-ECB.
    UnaryOperator<String> encryptPlainText = EncryptionUtil::encrypt;
    UnaryOperator<String> encryptAgain =
        value -> EncryptionUtil.encrypt(EncryptionUtil.decrypt(value));
    int upgraded =
        upgradeJson("providers", "credentials", null, encryptPlainText)
            + upgradeJson("nodes", "credentials", null, encryptPlainText)
            + upgradeJson("identity_providers", "metadata", IDENTITY_PROVIDER_SECRETS, encryptAgain)
            + upgradeText("system_settings", "smtp_password", encryptAgain)
            + upgradeRows(
                "vms", "customization", "::jsonb", customizationSecretService::upgradeSecrets);
    if (upgraded > 0) {
      logger.info("Re-encrypted the stored secrets of {} rows", upgraded);
    }
  }

  /**
   * @param secretKeys the JSON keys that hold secrets, or null if every value is one
   */
  private int upgradeJson(
      String table, String column, List<String> secretKeys, UnaryOperator<String> upgrade) {
    return upgradeRows(
        table,
        column,
        "::jsonb",
        json -> {
          Map<String, Object> values = mapper.readValue(json, MAP_TYPE);
          if (values == null) {
            return json;
          }
          boolean changed = false;
          for (Map.Entry<String, Object> entry : values.entrySet()) {
            if ((secretKeys == null || secretKeys.contains(entry.getKey()))
                && entry.getValue() instanceof String value
                && !EncryptionUtil.isCurrentFormat(value)) {
              entry.setValue(upgrade.apply(value));
              changed = true;
            }
          }
          return changed ? mapper.writeValueAsString(values) : json;
        });
  }

  private int upgradeText(String table, String column, UnaryOperator<String> upgrade) {
    return upgradeRows(
        table,
        column,
        "",
        value ->
            value.isEmpty() || EncryptionUtil.isCurrentFormat(value)
                ? value
                : upgrade.apply(value));
  }

  private int upgradeRows(String table, String column, String cast, UnaryOperator<String> upgrade) {
    int upgraded = 0;
    List<StoredValue> rows =
        jdbcTemplate.query(
            "SELECT id, "
                + column
                + "::text AS value FROM "
                + table
                + " WHERE "
                + column
                + " IS NOT NULL",
            (rs, rowNum) -> new StoredValue(rs.getObject("id", UUID.class), rs.getString("value")));
    for (StoredValue row : rows) {
      String replacement;
      try {
        replacement = upgrade.apply(row.value());
      } catch (RuntimeException e) {
        // Exception text could quote the secret, so only its type is logged.
        logger.warn(
            "Could not re-encrypt {}.{} of row {}: {}",
            table,
            column,
            row.id(),
            e.getClass().getSimpleName());
        continue;
      }
      if (!replacement.equals(row.value())) {
        upgraded +=
            jdbcTemplate.update(
                "UPDATE "
                    + table
                    + " SET "
                    + column
                    + " = ?"
                    + cast
                    + " WHERE id = ? AND "
                    + column
                    + " = ?"
                    + cast,
                replacement,
                row.id(),
                row.value());
      }
    }
    return upgraded;
  }

  private record StoredValue(UUID id, String value) {}
}
