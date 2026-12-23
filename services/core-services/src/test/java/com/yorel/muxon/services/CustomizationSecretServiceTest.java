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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.common.MuxonCryptoConfigUtil;
import com.yorel.muxon.customization.crypto.CustomizationSecretEncryptor;
import com.yorel.muxon.customization.model.VmCustomizationSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class CustomizationSecretServiceTest {

  private static final String PLAIN =
      "{\"osFamily\":\"linux\",\"windows\":{\"adminPassword\":\"win-pw\",\"joinDomain\":{\"domain\":\"corp\",\"password\":\"join-pw\"}},"
          + "\"linux\":{\"users\":[{\"name\":\"a\",\"password\":\"user-pw\"},{\"name\":\"b\"}]}}";

  private final ObjectMapper mapper = new ObjectMapper();
  private final CustomizationSecretService service = new CustomizationSecretService("", mapper);

  @BeforeEach
  void setKey() {
    EncryptionUtil.setKey(MuxonCryptoConfigUtil.generateEncryptionKey("local", 19, "passphrase"));
  }

  @Test
  void encryptsWithoutASeparateKey() {
    String stored = service.encryptSecrets(PLAIN);

    assertFalse(stored.contains("-pw"), stored);
    assertEquals(mapper.readTree(PLAIN), mapper.readTree(service.decryptSecrets(stored)));
  }

  @Test
  void upgradesPlainTextFromEarlierVersions() {
    assertEquals(mapper.readTree(PLAIN), mapper.readTree(service.decryptSecrets(PLAIN)));

    String upgraded = service.upgradeSecrets(PLAIN);

    assertFalse(upgraded.contains("-pw"), upgraded);
    assertEquals(mapper.readTree(PLAIN), mapper.readTree(service.decryptSecrets(upgraded)));
    assertSame(upgraded, service.upgradeSecrets(upgraded));
  }

  @Test
  void upgradesValuesEncryptedWithTheSeparateKey() {
    String key = CustomizationSecretEncryptor.generateKey();
    String old = json(new CustomizationSecretEncryptor(key).encrypt("win-pw"));
    CustomizationSecretService withKey = new CustomizationSecretService(key, mapper);

    assertEquals("win-pw", adminPassword(withKey.decryptSecrets(old)));

    // Once upgraded, the separate key is no longer needed.
    String upgraded = withKey.upgradeSecrets(old);
    assertTrue(EncryptionUtil.isCurrentFormat(adminPassword(upgraded)));
    assertEquals("win-pw", adminPassword(service.decryptSecrets(upgraded)));
  }

  @Test
  void refusesValuesThatTheSeparateKeyCannotRead() {
    String old =
        json(
            new CustomizationSecretEncryptor(CustomizationSecretEncryptor.generateKey())
                .encrypt("win-pw"));
    CustomizationSecretService otherKey =
        new CustomizationSecretService(CustomizationSecretEncryptor.generateKey(), mapper);

    assertThrows(IllegalStateException.class, () -> otherKey.upgradeSecrets(old));
  }

  @Test
  void readsDomainJoinPasswordThatTheSeparateKeyNeverCovered() {
    String key = CustomizationSecretEncryptor.generateKey();
    String old =
        "{\"windows\":{\"adminPassword\":\""
            + new CustomizationSecretEncryptor(key).encrypt("win-pw")
            + "\",\"joinDomain\":{\"domain\":\"corp\",\"password\":\"join-pw\"}}}";
    CustomizationSecretService withKey = new CustomizationSecretService(key, mapper);

    String upgraded = withKey.upgradeSecrets(old);

    assertFalse(upgraded.contains("join-pw"), upgraded);
    VmCustomizationSpec spec =
        mapper.readValue(service.decryptSecrets(upgraded), VmCustomizationSpec.class);
    assertEquals("win-pw", spec.getWindows().getAdminPassword());
    assertEquals("join-pw", spec.getWindows().getJoinDomain().getPassword());
  }

  @Test
  void redactsSecretsForLogs() {
    assertFalse(service.redactForLog(PLAIN).contains("-pw"));
  }

  private static String json(String adminPassword) {
    return "{\"windows\":{\"adminPassword\":\"" + adminPassword + "\"}}";
  }

  private String adminPassword(String json) {
    JsonNode windows = mapper.readTree(json).get("windows");
    return windows.get("adminPassword").asText();
  }
}
