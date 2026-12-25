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

import com.yorel.muxon.common.Constants;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.db.repository.AlertNotificationSettingsRepository;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Where alerts are sent. There is one such setting for the whole platform. */
@Service
public class AlertSettingsService {

  private static final UUID ID = UUID.fromString(Constants.SYSTEM_ID);
  private static final Pattern EMAIL = Pattern.compile("[^@\\s,;]+@[^@\\s,;]+");

  private final AlertNotificationSettingsRepository repository;

  public AlertSettingsService(AlertNotificationSettingsRepository repository) {
    this.repository = repository;
  }

  /** The stored setting, or the default, which sends nothing. */
  @Transactional(readOnly = true)
  public AlertNotificationSettingsEntity current() {
    return repository.findById(ID).orElseGet(AlertSettingsService::defaults);
  }

  public static List<String> recipients(AlertNotificationSettingsEntity settings) {
    return Arrays.stream(settings.getEmailRecipients().split(","))
        .filter(r -> !r.isEmpty())
        .toList();
  }

  /**
   * @param webhookSecret null keeps the stored secret, an empty string removes it
   */
  @Transactional
  public AlertNotificationSettingsEntity save(
      boolean emailEnabled,
      List<String> emailRecipients,
      boolean webhookEnabled,
      String webhookUrl,
      String webhookSecret,
      AlertSeverity minimumSeverity) {
    List<String> recipients =
        emailRecipients == null
            ? List.of()
            : emailRecipients.stream().map(String::trim).filter(r -> !r.isEmpty()).toList();
    for (String recipient : recipients) {
      if (!EMAIL.matcher(recipient).matches()) {
        throw new IllegalArgumentException("Not a valid email address: " + recipient);
      }
    }
    String url = webhookUrl == null || webhookUrl.isBlank() ? null : webhookUrl.trim();
    if (url != null) {
      requireHttpUrl(url);
    }
    if (emailEnabled && recipients.isEmpty()) {
      throw new IllegalArgumentException("Add at least one email recipient");
    }
    if (webhookEnabled && url == null) {
      throw new IllegalArgumentException("Set the webhook URL");
    }

    AlertNotificationSettingsEntity settings =
        repository.findById(ID).orElseGet(AlertSettingsService::defaults);
    // The secret was given for one receiver; a new receiver must not get signatures made with it.
    boolean newReceiver = url == null || !url.equals(settings.getWebhookUrl());
    if (webhookSecret != null) {
      settings.setWebhookSecret(
          webhookSecret.isEmpty() ? null : EncryptionUtil.encrypt(webhookSecret));
    } else if (newReceiver) {
      settings.setWebhookSecret(null);
    }
    settings.setEmailEnabled(emailEnabled);
    settings.setEmailRecipients(String.join(",", recipients));
    settings.setWebhookEnabled(webhookEnabled);
    settings.setWebhookUrl(url);
    settings.setMinimumSeverity(minimumSeverity.name());
    return repository.save(settings);
  }

  private static void requireHttpUrl(String url) {
    try {
      URI uri = new URI(url);
      if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
          && uri.getHost() != null
          && uri.getUserInfo() == null) {
        return;
      }
    } catch (URISyntaxException e) {
      // Refused below.
    }
    throw new IllegalArgumentException(
        "The webhook URL must be an http or https address without a user name");
  }

  private static AlertNotificationSettingsEntity defaults() {
    AlertNotificationSettingsEntity settings = new AlertNotificationSettingsEntity();
    settings.setId(ID);
    settings.setEmailRecipients("");
    settings.setMinimumSeverity(AlertSeverity.WARNING.name());
    return settings;
  }
}
