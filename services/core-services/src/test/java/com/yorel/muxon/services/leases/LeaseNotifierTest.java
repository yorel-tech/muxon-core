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
package com.yorel.muxon.services.leases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.services.SmtpMailer;
import com.yorel.muxon.services.leases.LeaseStore.DueNotice;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LeaseNotifierTest {

  private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
  private static final Instant END = Instant.parse("2026-12-26T12:00:00Z");

  private final LeaseStore store = mock(LeaseStore.class);
  private final SystemSettingsRepository settings = mock(SystemSettingsRepository.class);
  private final SmtpMailer mailer = mock(SmtpMailer.class);
  private final LeaseNotifier notifier = new LeaseNotifier(store, settings, mailer);
  private final SystemSettingsEntity smtp = new SystemSettingsEntity();

  @BeforeEach
  void setUp() {
    smtp.setSmtpHost("mail.example.com");
    smtp.setSmtpEnabled(true);
    when(settings.findSystemSettings()).thenReturn(Optional.of(smtp));
  }

  @Test
  void aNoticeIsSentToWhoeverSetTheDate() {
    DueNotice notice = due("EXPIRING", END, END, "sam@example.com", 0);

    notifier.sendDue(NOW);

    verify(mailer)
        .send(
            eq(smtp),
            eq("sam@example.com"),
            eq("[Muxon] VM web expires on 26 December 2026, 12:00 UTC"),
            anyString());
    verify(store).finishNotice(notice.id(), "SENT", null);
  }

  @Test
  void aNoticeAboutAnEarlierDateIsDropped() {
    DueNotice notice = due("EXPIRED", END, END.plusSeconds(60), "sam@example.com", 0);

    notifier.sendDue(NOW);

    verifyNoInteractions(mailer);
    verify(store).finishNotice(eq(notice.id()), eq("SKIPPED"), any());
  }

  @Test
  void withoutAnAddressOrAMailServerNothingIsSent() {
    DueNotice noAddress = due("EXPIRED", END, END, null, 0);
    notifier.sendDue(NOW);
    verify(store).finishNotice(eq(noAddress.id()), eq("SKIPPED"), any());

    smtp.setSmtpEnabled(false);
    DueNotice noServer = due("EXPIRED", END, END, "sam@example.com", 0);
    notifier.sendDue(NOW);
    verify(store).finishNotice(eq(noServer.id()), eq("SKIPPED"), any());

    verifyNoInteractions(mailer);
  }

  @Test
  void aFailedEmailIsTriedAgainAndThenGivenUp() {
    doThrow(new IllegalStateException("refused")).when(mailer).send(any(), any(), any(), any());

    DueNotice first = due("EXPIRED", END, END, "sam@example.com", 0);
    notifier.sendDue(NOW);
    verify(store).retryNotice(first.id(), 1, "refused", NOW.plus(Duration.ofMinutes(5)));

    DueNotice last = due("EXPIRED", END, END, "sam@example.com", LeaseNotifier.MAX_ATTEMPTS - 1);
    notifier.sendDue(NOW);
    verify(store).finishNotice(last.id(), "FAILED", "refused");
  }

  @Test
  void theDeletionNoticeSaysWhen() {
    DueNotice notice = due("DELETING", END, END.minus(Duration.ofDays(7)), "sam@example.com", 0);

    assertEquals(
        "[Muxon] VM web will be deleted on 26 December 2026, 12:00 UTC",
        LeaseNotifier.subject(notice));
    assertTrue(LeaseNotifier.body(notice).contains("will be deleted on 26 December 2026"));
  }

  private DueNotice due(
      String kind, Instant about, Instant expiresAt, String recipient, int attempts) {
    Instant start = NOW.minus(Duration.ofDays(30));
    Lease lease =
        new Lease(
            UUID.randomUUID(),
            LeaseTarget.vm(UUID.randomUUID(), UUID.randomUUID()),
            expiresAt,
            start,
            UUID.randomUUID(),
            0,
            start);
    DueNotice notice =
        new DueNotice(UUID.randomUUID(), kind, about, attempts, lease, "web", "Acme", recipient);
    when(store.findDueNotices(NOW)).thenReturn(List.of(notice));
    return notice;
  }
}
