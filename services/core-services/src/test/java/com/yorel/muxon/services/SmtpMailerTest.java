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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.yorel.muxon.api.model.TestEmailRequest;
import com.yorel.muxon.common.Constants;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.web.exceptions.ActionNotAllowedException;
import jakarta.mail.internet.MimeMessage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

/** Sends test emails to an SMTP server inside the test. */
class SmtpMailerTest {

  private static final UUID SYSTEM_ID = UUID.fromString(Constants.SYSTEM_ID);

  private final GreenMail server =
      new GreenMail(new ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP));
  private final SystemSettingsEntity settings = new SystemSettingsEntity();
  private final SystemSettingsService service = new SystemSettingsService();

  @BeforeEach
  void setUp() {
    EncryptionUtil.setKey("0123456789abcdef0123456789abcdef");
    server.start();
    server.setUser("muxon@example.com", "mailer", "secret");
    settings.setSmtpEnabled(false);
    settings.setSmtpHost("127.0.0.1");
    settings.setSmtpPort(server.getSmtp().getPort());
    settings.setSmtpFromEmail("muxon@example.com");
    settings.setSmtpUseTls(false);

    SystemSettingsRepository repository = mock(SystemSettingsRepository.class);
    when(repository.findByTenantId(SYSTEM_ID)).thenReturn(Optional.of(settings));
    ReflectionTestUtils.setField(service, "settingsRepository", repository);
    ReflectionTestUtils.setField(service, "smtpMailer", new SmtpMailer());
  }

  @AfterEach
  void tearDown() {
    server.stop();
  }

  @Test
  void testEmailArrives() throws Exception {
    service.sendTestEmail(
        SYSTEM_ID,
        new TestEmailRequest().to("admin@example.com").subject("Hello\r\nBcc: x@y").body("Grüße"));

    MimeMessage received = onlyMessage();
    assertEquals("admin@example.com", received.getAllRecipients()[0].toString());
    assertEquals("muxon@example.com", received.getFrom()[0].toString());
    assertEquals("Hello Bcc: x@y", received.getSubject());
    assertEquals("Grüße", received.getContent().toString().strip());
  }

  @Test
  void subjectAndBodyHaveDefaults() throws Exception {
    sendTest();

    assertEquals("Muxon test email", onlyMessage().getSubject());
    assertTrue(GreenMailUtil.getBody(onlyMessage()).contains("test email from Muxon"));
  }

  @Test
  void signsInWithTheStoredPassword() {
    server.getUserManager().setAuthRequired(true);
    settings.setSmtpUsername("mailer");
    settings.setSmtpPassword(EncryptionUtil.encrypt("secret"));

    sendTest();

    assertEquals(1, server.getReceivedMessages().length);
  }

  @Test
  void wrongPasswordIsReported() {
    settings.setSmtpUsername("mailer");
    settings.setSmtpPassword(EncryptionUtil.encrypt("wrong"));

    assertFailsWith("did not accept the user name or password: 535");
  }

  @Test
  void unreachableServerIsReported() {
    server.stop();

    assertFailsWith("Connection refused");
  }

  @Test
  void untrustedCertificateIsRefused() {
    settings.setSmtpUseTls(true);

    assertFailsWith("unable to find valid certification path");
    assertEquals(0, server.getReceivedMessages().length);
  }

  @Test
  void sendsNothingWhenTheServerOffersNoEncryption() throws Exception {
    settings.setSmtpUseTls(true);
    settings.setSmtpUsername("mailer");
    settings.setSmtpPassword(EncryptionUtil.encrypt("secret"));
    List<String> received = new CopyOnWriteArrayList<>();

    try (ServerSocket plainServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      settings.setSmtpPort(plainServer.getLocalPort());
      Thread.ofVirtual().start(() -> answerWithoutStartTls(plainServer, received));

      assertFailsWith("STARTTLS is required");
    }
    assertTrue(
        received.stream().allMatch(line -> line.startsWith("EHLO") || line.equals("QUIT")),
        received.toString());
  }

  @Test
  void port465UsesImplicitTls() {
    settings.setSmtpUseTls(true);
    settings.setSmtpPort(465);

    Properties properties = SmtpMailer.createSender(settings).getJavaMailProperties();

    assertEquals("true", properties.get("mail.smtp.ssl.enable"));
    assertEquals(null, properties.get("mail.smtp.starttls.enable"));
  }

  @Test
  void hostAndFromAddressAreNeeded() {
    settings.setSmtpFromEmail("");
    assertThrows(ActionNotAllowedException.class, this::sendTest);

    settings.setSmtpFromEmail("muxon@example.com");
    settings.setSmtpHost(null);
    assertThrows(ActionNotAllowedException.class, this::sendTest);
  }

  private static void answerWithoutStartTls(ServerSocket plainServer, List<String> received) {
    try (Socket client = plainServer.accept();
        BufferedReader in =
            new BufferedReader(
                new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII))) {
      OutputStream out = client.getOutputStream();
      out.write("220 test\r\n".getBytes(StandardCharsets.US_ASCII));
      String line;
      while ((line = in.readLine()) != null) {
        received.add(line);
        String answer =
            line.startsWith("EHLO") ? "250-test\r\n250 AUTH PLAIN LOGIN\r\n" : "221 bye\r\n";
        out.write(answer.getBytes(StandardCharsets.US_ASCII));
      }
    } catch (IOException e) {
      // The client hung up.
    }
  }

  private void sendTest() {
    service.sendTestEmail(SYSTEM_ID, new TestEmailRequest().to("admin@example.com"));
  }

  private void assertFailsWith(String reason) {
    ResponseStatusException e = assertThrows(ResponseStatusException.class, this::sendTest);
    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());
    assertTrue(e.getReason().contains(reason), e.getReason());
  }

  private MimeMessage onlyMessage() {
    assertEquals(1, server.getReceivedMessages().length);
    return server.getReceivedMessages()[0];
  }
}
