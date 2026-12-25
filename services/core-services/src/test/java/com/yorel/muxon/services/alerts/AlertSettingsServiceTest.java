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
package com.yorel.muxon.services.alerts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.db.repository.AlertNotificationSettingsRepository;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AlertSettingsServiceTest {

  private final AtomicReference<AlertNotificationSettingsEntity> stored = new AtomicReference<>();
  private AlertSettingsService service;

  @BeforeEach
  void setUp() {
    EncryptionUtil.setKey("0123456789abcdef0123456789abcdef");
    AlertNotificationSettingsRepository repository =
        mock(AlertNotificationSettingsRepository.class);
    when(repository.findById(any())).thenAnswer(call -> Optional.ofNullable(stored.get()));
    when(repository.save(any()))
        .thenAnswer(
            call -> {
              stored.set(call.getArgument(0));
              return call.getArgument(0);
            });
    service = new AlertSettingsService(repository);
  }

  private AlertNotificationSettingsEntity webhook(String url, String secret) {
    return service.save(false, null, true, url, secret, AlertSeverity.WARNING);
  }

  @Test
  void nothingIsSentUntilItIsSetUp() {
    assertEquals(false, service.current().isEmailEnabled());
    assertEquals(false, service.current().isWebhookEnabled());
    assertEquals(List.of(), AlertSettingsService.recipients(service.current()));
  }

  @Test
  void theSecretIsStoredEncryptedAndKeptOnlyForTheSameReceiver() {
    String encrypted = webhook("https://a.example/hook", "s3cret").getWebhookSecret();
    assertEquals("s3cret", EncryptionUtil.decrypt(encrypted));
    assertEquals(encrypted, webhook("https://a.example/hook", null).getWebhookSecret());
    assertNull(webhook("https://b.example/hook", null).getWebhookSecret());
    assertNotNull(webhook("https://b.example/hook", "other").getWebhookSecret());
    assertNull(webhook("https://b.example/hook", "").getWebhookSecret());
  }

  @Test
  void keepsTheRecipients() {
    var saved =
        service.save(
            true,
            List.of(" a@example.com ", "", "b@example.com"),
            false,
            "",
            null,
            AlertSeverity.CRITICAL);
    assertEquals(List.of("a@example.com", "b@example.com"), AlertSettingsService.recipients(saved));
    assertEquals("CRITICAL", saved.getMinimumSeverity());
  }

  @ParameterizedTest
  @ValueSource(strings = {"ftp://a.example", "file:///etc/passwd", "a.example", "http://u:p@h/x"})
  void refusesAWebhookThatIsNotAPlainHttpAddress(String url) {
    assertThrows(IllegalArgumentException.class, () -> webhook(url, null));
  }

  @Test
  void refusesAChannelWithoutAReceiver() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.save(true, List.of(), false, null, null, AlertSeverity.WARNING));
    assertThrows(IllegalArgumentException.class, () -> webhook(" ", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.save(true, List.of("nobody"), false, null, null, AlertSeverity.WARNING));
  }
}
