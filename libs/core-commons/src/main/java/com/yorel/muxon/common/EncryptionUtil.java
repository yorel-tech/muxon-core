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

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts secrets that Muxon stores.
 *
 * <p>New values use AES-256-GCM with a random nonce and are written as {@code v2:<base64 of nonce +
 * ciphertext + tag>}. Values without the prefix are in the old AES-ECB format. They can still be
 * read, but are never written.
 */
public class EncryptionUtil {

  private static final String ALGORITHM = "AES";
  private static final String V2_PREFIX = "v2:";
  private static final String V2_TRANSFORMATION = "AES/GCM/NoPadding";
  private static final String V2_KEY_LABEL = "muxon-stored-secrets-v2";
  private static final int V2_NONCE_BYTES = 12;
  private static final int V2_TAG_BITS = 128;
  private static final String LEGACY_TRANSFORMATION = "AES/ECB/PKCS5Padding";

  private static final SecureRandom RANDOM = new SecureRandom();
  private static volatile String SECRET_KEY;

  public static void setKey(String key) {
    SECRET_KEY = key;
  }

  private static byte[] keyMaterial() {
    String key = SECRET_KEY;
    if (key == null) {
      throw new IllegalStateException("Encryption key not set");
    }
    return key.getBytes(StandardCharsets.UTF_8);
  }

  /** A separate 256-bit key, so the old and new formats never share one. */
  private static SecretKey v2Key() throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(keyMaterial(), "HmacSHA256"));
    return new SecretKeySpec(mac.doFinal(V2_KEY_LABEL.getBytes(StandardCharsets.UTF_8)), ALGORITHM);
  }

  public static String encrypt(String value) {
    try {
      byte[] nonce = new byte[V2_NONCE_BYTES];
      RANDOM.nextBytes(nonce);
      Cipher cipher = Cipher.getInstance(V2_TRANSFORMATION);
      cipher.init(Cipher.ENCRYPT_MODE, v2Key(), new GCMParameterSpec(V2_TAG_BITS, nonce));
      byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
      byte[] combined = Arrays.copyOf(nonce, nonce.length + encrypted.length);
      System.arraycopy(encrypted, 0, combined, nonce.length, encrypted.length);
      return V2_PREFIX + Base64.getEncoder().encodeToString(combined);
    } catch (Exception e) {
      throw new RuntimeException("Error encrypting value", e);
    }
  }

  /** Decrypts a value in the current or the old format. */
  public static String decrypt(String encryptedValue) {
    try {
      return isCurrentFormat(encryptedValue)
          ? decryptV2(encryptedValue.substring(V2_PREFIX.length()))
          : decryptLegacy(encryptedValue);
    } catch (Exception e) {
      throw new RuntimeException("Error decrypting value", e);
    }
  }

  /** Whether the value was written by {@link #encrypt} in the current format. */
  public static boolean isCurrentFormat(String value) {
    return value != null && value.startsWith(V2_PREFIX);
  }

  private static String decryptV2(String encoded) throws GeneralSecurityException {
    byte[] combined = Base64.getDecoder().decode(encoded);
    Cipher cipher = Cipher.getInstance(V2_TRANSFORMATION);
    cipher.init(
        Cipher.DECRYPT_MODE,
        v2Key(),
        new GCMParameterSpec(V2_TAG_BITS, combined, 0, V2_NONCE_BYTES));
    byte[] decrypted = cipher.doFinal(combined, V2_NONCE_BYTES, combined.length - V2_NONCE_BYTES);
    return new String(decrypted, StandardCharsets.UTF_8);
  }

  private static String decryptLegacy(String encoded) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance(LEGACY_TRANSFORMATION);
    cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyMaterial(), ALGORITHM));
    return new String(cipher.doFinal(Base64.getDecoder().decode(encoded)), StandardCharsets.UTF_8);
  }

  public static String generateKey() {
    try {
      KeyGenerator keyGenerator = KeyGenerator.getInstance(ALGORITHM);
      keyGenerator.init(128); // AES-128
      SecretKey secretKey = keyGenerator.generateKey();
      return Base64.getEncoder().encodeToString(secretKey.getEncoded());
    } catch (NoSuchAlgorithmException e) {
      throw new RuntimeException("Error generating encryption key", e);
    }
  }
}
