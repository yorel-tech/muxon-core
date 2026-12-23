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
import com.yorel.muxon.customization.crypto.CustomizationSecretEncryptor;
import java.util.function.UnaryOperator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Encrypts the password fields of a customization JSON before it is stored, and decrypts them for
 * the worker.
 *
 * <p>Fields operated on:
 *
 * <ul>
 *   <li>{@code windows.adminPassword}
 *   <li>{@code windows.joinDomain.password}
 *   <li>{@code linux.users[].password}
 * </ul>
 *
 * <p>New values are encrypted with the instance key, like every other stored secret. Earlier
 * versions used {@code muxon.customization.encryption-key} if it was set, and plain text if not.
 * Both can still be read, so an installation that set the key must keep it until the stored values
 * have been upgraded. The domain join password was always stored as plain text.
 */
@Service
public class CustomizationSecretService {

  private static final String REDACTED = "[REDACTED]";

  /** Reads values from earlier versions; null if no separate key was configured. */
  private final CustomizationSecretEncryptor legacyEncryptor;

  private final ObjectMapper objectMapper;

  public CustomizationSecretService(
      @Value("${muxon.customization.encryption-key:}") String legacyBase64Key,
      ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
    this.legacyEncryptor =
        legacyBase64Key == null || legacyBase64Key.isBlank()
            ? null
            : new CustomizationSecretEncryptor(legacyBase64Key);
  }

  /** Returns the customization JSON with every secret field encrypted. */
  public String encryptSecrets(String customizationJson) {
    return replaceSecrets(
        customizationJson, EncryptionUtil::encrypt, EncryptionUtil::encrypt, "encrypt");
  }

  /** Returns the customization JSON with plain text secrets, for use by the worker only. */
  public String decryptSecrets(String customizationJson) {
    return replaceSecrets(
        customizationJson, this::decrypt, CustomizationSecretService::decryptJoin, "decrypt");
  }

  /** Returns stored customization JSON with secrets from earlier versions encrypted again. */
  public String upgradeSecrets(String customizationJson) {
    return replaceSecrets(
        customizationJson,
        value ->
            EncryptionUtil.isCurrentFormat(value) ? value : EncryptionUtil.encrypt(decrypt(value)),
        value -> EncryptionUtil.isCurrentFormat(value) ? value : EncryptionUtil.encrypt(value),
        "upgrade");
  }

  /**
   * Return a log-safe copy of the customization JSON with all secret fields replaced by {@code
   * "[REDACTED]"}. Never throws — falls back to a static placeholder on error.
   */
  public String redactForLog(String customizationJson) {
    try {
      return replaceSecrets(customizationJson, value -> REDACTED, value -> REDACTED, "redact");
    } catch (RuntimeException e) {
      return "<customization json redaction failed>";
    }
  }

  private String decrypt(String value) {
    if (EncryptionUtil.isCurrentFormat(value)) {
      return EncryptionUtil.decrypt(value);
    }
    return legacyEncryptor == null ? value : legacyEncryptor.decrypt(value);
  }

  private static String decryptJoin(String value) {
    return EncryptionUtil.isCurrentFormat(value) ? EncryptionUtil.decrypt(value) : value;
  }

  /**
   * Returns the same string if no secret changed.
   *
   * @param joinOperation applied to the domain join password, whose earlier format differs
   */
  private String replaceSecrets(
      String json,
      UnaryOperator<String> operation,
      UnaryOperator<String> joinOperation,
      String verb) {
    if (json == null) return null;
    try {
      JsonNode root = objectMapper.readTree(json);
      JsonNode windows = root.get("windows");
      boolean changed = replaceField(windows, "adminPassword", operation);
      if (windows != null) {
        changed |= replaceField(windows.get("joinDomain"), "password", joinOperation);
      }
      JsonNode linux = root.get("linux");
      JsonNode users = linux == null ? null : linux.get("users");
      if (users != null && users.isArray()) {
        for (JsonNode user : users) {
          changed |= replaceField(user, "password", operation);
        }
      }
      return changed ? objectMapper.writeValueAsString(root) : json;
    } catch (RuntimeException e) {
      throw new IllegalStateException("Failed to " + verb + " customization secrets", e);
    }
  }

  private static boolean replaceField(
      JsonNode parent, String field, UnaryOperator<String> operation) {
    if (!(parent instanceof ObjectNode object)) return false;
    JsonNode node = object.get(field);
    String value = node == null || node.isNull() ? null : node.asText();
    if (value == null || value.isBlank()) return false;
    String replacement = operation.apply(value);
    object.put(field, replacement);
    return !replacement.equals(value);
  }
}
