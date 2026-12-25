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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yorel.muxon.common.EncryptionUtil;
import org.junit.jupiter.api.Test;

class EncryptedStringConverterTest {

  private final EncryptedStringConverter converter = new EncryptedStringConverter();

  @Test
  void theColumnHoldsOnlyTheEncryptedValue() {
    EncryptionUtil.setKey(EncryptionUtil.generateKey());
    String column = converter.convertToDatabaseColumn("s3cret");
    assertFalse(column.contains("s3cret"));
    assertEquals("s3cret", converter.convertToEntityAttribute(column));
    assertNull(converter.convertToDatabaseColumn(null));
    assertNull(converter.convertToEntityAttribute(null));
  }
}
