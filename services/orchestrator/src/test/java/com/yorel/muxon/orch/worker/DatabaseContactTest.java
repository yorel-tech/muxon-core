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
package com.yorel.muxon.orch.worker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Claims are only taken over once living workers had the time to renew theirs. */
class DatabaseContactTest {

  private static final Duration MINUTE = Duration.ofSeconds(60);

  private long now = -5;
  private final DatabaseContact contact = new DatabaseContact(Duration.ofSeconds(40), () -> now);

  @Test
  void lastsFromTheFirstContact() {
    assertFalse(contact.hasLasted(Duration.ZERO));

    reachedEveryTenSeconds(5);
    assertFalse(contact.hasLasted(MINUTE));
    reachedEveryTenSeconds(2);
    assertTrue(contact.hasLasted(MINUTE));
  }

  @Test
  void anOutageStartsItAgain() {
    reachedEveryTenSeconds(7);
    contact.lost();
    assertFalse(contact.hasLasted(MINUTE));

    reachedEveryTenSeconds(1);
    assertFalse(contact.hasLasted(MINUTE));
    reachedEveryTenSeconds(6);
    assertTrue(contact.hasLasted(MINUTE));
  }

  @Test
  void aCallThatHungCountsAsAnOutage() {
    reachedEveryTenSeconds(7);
    now += TimeUnit.SECONDS.toNanos(50);
    contact.reached();

    assertFalse(contact.hasLasted(MINUTE));
  }

  private void reachedEveryTenSeconds(int times) {
    for (int i = 0; i < times; i++) {
      now += TimeUnit.SECONDS.toNanos(10);
      contact.reached();
    }
  }
}
