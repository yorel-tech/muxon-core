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

import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.services.SmtpMailer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Emails the queued notices to whoever set the expiry date last. */
@Service
public class LeaseNotifier {

  static final int MAX_ATTEMPTS = 5;
  private static final Duration RETRY_AFTER = Duration.ofMinutes(5);
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("d MMMM uuuu, HH:mm 'UTC'", Locale.ENGLISH)
          .withZone(ZoneOffset.UTC);

  private final LeaseStore store;
  private final SystemSettingsRepository systemSettings;
  private final SmtpMailer mailer;

  public LeaseNotifier(
      LeaseStore store, SystemSettingsRepository systemSettings, SmtpMailer mailer) {
    this.store = store;
    this.systemSettings = systemSettings;
    this.mailer = mailer;
  }

  public void sendDue(Instant now) {
    for (LeaseStore.DueNotice notice : store.findDueNotices(now)) {
      String reason = reasonToSkip(notice);
      if (reason != null) {
        store.finishNotice(notice.id(), "SKIPPED", reason);
        continue;
      }
      SystemSettingsEntity smtp = systemSettings.findSystemSettings().orElse(null);
      if (smtp == null
          || smtp.getSmtpHost() == null
          || smtp.getSmtpHost().isBlank()
          || Boolean.FALSE.equals(smtp.getSmtpEnabled())) {
        store.finishNotice(notice.id(), "SKIPPED", "Email is not set up");
        continue;
      }
      try {
        mailer.send(smtp, notice.recipient(), subject(notice), body(notice));
        store.finishNotice(notice.id(), "SENT", null);
      } catch (RuntimeException e) {
        failed(notice, e, now);
      }
    }
  }

  private void failed(LeaseStore.DueNotice notice, RuntimeException e, Instant now) {
    String error =
        e instanceof ResponseStatusException status ? status.getReason() : e.getMessage();
    if (notice.attempts() + 1 >= MAX_ATTEMPTS) {
      store.finishNotice(notice.id(), "FAILED", error);
    } else {
      store.retryNotice(notice.id(), notice.attempts() + 1, error, now.plus(RETRY_AFTER));
    }
  }

  private static String reasonToSkip(LeaseStore.DueNotice notice) {
    boolean renewed =
        LeaseEnforcer.DELETING.equals(notice.kind())
            ? notice.lease().expiresAt().isAfter(notice.about())
            : !notice.lease().expiresAt().equals(notice.about());
    if (renewed) {
      return "The date was changed";
    }
    if (notice.recipient() == null || notice.recipient().isBlank()) {
      return "No email address is known";
    }
    return null;
  }

  static String subject(LeaseStore.DueNotice notice) {
    String what = what(notice);
    return "[Muxon] "
        + switch (notice.kind()) {
          case LeaseEnforcer.EXPIRED -> what + " has expired";
          case LeaseEnforcer.DELETING ->
              what + " will be deleted on " + TIME.format(notice.about());
          default -> what + " expires on " + TIME.format(notice.about());
        };
  }

  static String body(LeaseStore.DueNotice notice) {
    boolean stack = notice.lease().target().kind() == LeaseTarget.Kind.STACK;
    String vms = stack ? "its VMs are" : "it is";
    String text =
        switch (notice.kind()) {
          case LeaseEnforcer.EXPIRED ->
              "%s in tenant %s expired on %s, so %s being stopped. To use it again, set a later"
                  + " expiry date in Muxon and start it.";
          case LeaseEnforcer.DELETING ->
              "%s in tenant %s has expired and will be deleted on %s. Until then %s kept, stopped."
                  + " To keep it, set a later expiry date in Muxon.";
          default ->
              "%s in tenant %s expires on %s. Then %s stopped. To keep it running, set a later"
                  + " expiry date in Muxon.";
        };
    return text.formatted(what(notice), notice.tenantName(), TIME.format(notice.about()), vms)
        + "\n\nYou get this email because you set the expiry date.\n";
  }

  private static String what(LeaseStore.DueNotice notice) {
    boolean stack = notice.lease().target().kind() == LeaseTarget.Kind.STACK;
    return (stack ? "Stack " : "VM ") + notice.targetName();
  }
}
