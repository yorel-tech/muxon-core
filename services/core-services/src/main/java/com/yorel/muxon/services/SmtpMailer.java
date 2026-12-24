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
import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.web.exceptions.ActionNotAllowedException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Sends email through the SMTP server in the notification settings. */
@Component
public class SmtpMailer {

  private static final int DEFAULT_PORT = 587;
  private static final int IMPLICIT_TLS_PORT = 465;
  private static final String TIMEOUT_MILLIS = "10000";

  /**
   * Returns once the SMTP server has accepted the message.
   *
   * @throws ActionNotAllowedException when the settings have no host or no from address
   * @throws ResponseStatusException with status 502 when the server cannot be reached or refuses
   */
  public void send(SystemSettingsEntity settings, String to, String subject, String body) {
    if (isBlank(settings.getSmtpHost())) {
      throw new ActionNotAllowedException("Save an SMTP host before sending email");
    }
    if (isBlank(settings.getSmtpFromEmail())) {
      throw new ActionNotAllowedException("Save a from address before sending email");
    }

    SimpleMailMessage message = new SimpleMailMessage();
    message.setFrom(settings.getSmtpFromEmail());
    message.setTo(to);
    // A line break would end the header.
    message.setSubject(subject.replaceAll("\\s+", " "));
    message.setText(body);

    JavaMailSenderImpl sender = createSender(settings);
    try {
      sender.send(message);
    } catch (MailParseException e) {
      throw new IllegalArgumentException("Not a valid email address: " + reason(e), e);
    } catch (MailAuthenticationException e) {
      throw failure(sender, "did not accept the user name or password", e);
    } catch (MailException e) {
      throw failure(sender, "did not take the email", e);
    }
  }

  static JavaMailSenderImpl createSender(SystemSettingsEntity settings) {
    JavaMailSenderImpl sender = new JavaMailSenderImpl();
    sender.setHost(settings.getSmtpHost().trim());
    sender.setPort(settings.getSmtpPort() != null ? settings.getSmtpPort() : DEFAULT_PORT);
    sender.setDefaultEncoding(StandardCharsets.UTF_8.name());

    Properties properties = sender.getJavaMailProperties();
    properties.put("mail.smtp.connectiontimeout", TIMEOUT_MILLIS);
    properties.put("mail.smtp.timeout", TIMEOUT_MILLIS);
    properties.put("mail.smtp.writetimeout", TIMEOUT_MILLIS);

    if (!isBlank(settings.getSmtpUsername())) {
      properties.put("mail.smtp.auth", "true");
      sender.setUsername(settings.getSmtpUsername());
      if (settings.getSmtpPassword() != null) {
        sender.setPassword(EncryptionUtil.decrypt(settings.getSmtpPassword()));
      }
    }

    if (!Boolean.FALSE.equals(settings.getSmtpUseTls())) {
      properties.put("mail.smtp.ssl.checkserveridentity", "true");
      if (sender.getPort() == IMPLICIT_TLS_PORT) {
        properties.put("mail.smtp.ssl.enable", "true");
      } else {
        // Required, so that the password is never sent over an unencrypted connection.
        properties.put("mail.smtp.starttls.enable", "true");
        properties.put("mail.smtp.starttls.required", "true");
      }
    }
    return sender;
  }

  private static ResponseStatusException failure(
      JavaMailSenderImpl sender, String what, MailException e) {
    return new ResponseStatusException(
        HttpStatus.BAD_GATEWAY,
        "%s:%d %s: %s".formatted(sender.getHost(), sender.getPort(), what, reason(e)),
        e);
  }

  /** The innermost message, which is the SMTP server's or the network's own. */
  private static String reason(MailException e) {
    Throwable cause = e;
    if (e instanceof MailSendException sendException
        && sendException.getMessageExceptions().length > 0) {
      cause = sendException.getMessageExceptions()[0];
    }
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    if (cause instanceof UnknownHostException) {
      return "unknown host";
    }
    return cause.getMessage() != null
        ? cause.getMessage().strip()
        : cause.getClass().getSimpleName();
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
