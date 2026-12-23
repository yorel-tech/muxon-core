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
package com.yorel.muxon.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EncryptionUtilTest {

  /** "Infr0n@1234", written by the AES-ECB version of this class with the key below. */
  private static final String LEGACY_VALUE = "gBdzJecS4h0Jaa/nbDYmYQ==";

  @BeforeEach
  void setKey() {
    EncryptionUtil.setKey(MuxonCryptoConfigUtil.generateEncryptionKey("local", 19, "passphrase"));
  }

  @Test
  void roundTripsInTheCurrentFormat() {
    String encrypted = EncryptionUtil.encrypt("pässword");
    assertTrue(EncryptionUtil.isCurrentFormat(encrypted));
    assertEquals("pässword", EncryptionUtil.decrypt(encrypted));
    assertEquals("", EncryptionUtil.decrypt(EncryptionUtil.encrypt("")));
  }

  @Test
  void equalSecretsDoNotLookEqual() {
    assertNotEquals(EncryptionUtil.encrypt("same"), EncryptionUtil.encrypt("same"));
  }

  @Test
  void stillReadsValuesFromTheOldFormat() {
    assertFalse(EncryptionUtil.isCurrentFormat(LEGACY_VALUE));
    assertEquals("Infr0n@1234", EncryptionUtil.decrypt(LEGACY_VALUE));
  }

  @Test
  void rejectsAChangedValue() {
    String encrypted = EncryptionUtil.encrypt("secret");
    byte[] bytes = Base64.getDecoder().decode(encrypted.substring("v2:".length()));
    bytes[bytes.length - 1] ^= 1;
    String tampered = "v2:" + Base64.getEncoder().encodeToString(bytes);
    assertThrows(RuntimeException.class, () -> EncryptionUtil.decrypt(tampered));
  }

  @Test
  void rejectsAnotherInstancesKey() {
    String encrypted = EncryptionUtil.encrypt("secret");
    EncryptionUtil.setKey(MuxonCryptoConfigUtil.generateEncryptionKey("local", 20, "passphrase"));
    assertThrows(RuntimeException.class, () -> EncryptionUtil.decrypt(encrypted));
  }
}
