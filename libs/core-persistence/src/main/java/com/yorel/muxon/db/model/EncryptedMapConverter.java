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
package com.yorel.muxon.db.model;

import com.yorel.muxon.common.EncryptionUtil;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Stores a credential map as JSON whose values are encrypted. Keys stay readable. Values written
 * before encryption was added are plain text and are returned as they are.
 */
@Converter
public class EncryptedMapConverter implements AttributeConverter<Map<String, String>, String> {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<LinkedHashMap<String, String>> MAP_TYPE =
      new TypeReference<>() {};

  @Override
  public String convertToDatabaseColumn(Map<String, String> attribute) {
    if (attribute == null) {
      return null;
    }
    Map<String, String> encrypted = new LinkedHashMap<>();
    attribute.forEach(
        (key, value) -> encrypted.put(key, value == null ? null : EncryptionUtil.encrypt(value)));
    return MAPPER.writeValueAsString(encrypted);
  }

  @Override
  public Map<String, String> convertToEntityAttribute(String column) {
    if (column == null) {
      return null;
    }
    Map<String, String> credentials;
    try {
      credentials = MAPPER.readValue(column, MAP_TYPE);
    } catch (JacksonException e) {
      // The parser's message can quote the column, so it is left out.
      throw new IllegalStateException("Stored credentials are not a JSON object of strings");
    }
    if (credentials != null) {
      credentials.replaceAll(
          (key, value) ->
              EncryptionUtil.isCurrentFormat(value) ? EncryptionUtil.decrypt(value) : value);
    }
    return credentials;
  }
}
