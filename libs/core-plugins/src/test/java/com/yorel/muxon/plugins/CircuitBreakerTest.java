/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.plugins;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

  private final AtomicLong clock = new AtomicLong();
  private final CircuitBreaker breaker = new CircuitBreaker(3, Duration.ofSeconds(30), clock::get);

  private void fail(int times) {
    for (int i = 0; i < times; i++) {
      assertTrue(breaker.allows());
      breaker.failed();
    }
  }

  @Test
  void opensOnlyAfterFailuresInARow() {
    fail(2);
    breaker.succeeded();
    fail(2);
    assertTrue(breaker.allows());
    breaker.failed();
    assertFalse(breaker.allows());
  }

  @Test
  void letsOneCallThroughAfterThePause() {
    fail(3);
    clock.addAndGet(Duration.ofSeconds(31).toNanos());
    assertTrue(breaker.allows());
    assertFalse(breaker.allows(), "the others wait for the result of the first");
    breaker.succeeded();
    assertTrue(breaker.allows());
  }

  @Test
  void staysOpenWhenThatCallFails() {
    fail(3);
    clock.addAndGet(Duration.ofSeconds(31).toNanos());
    assertTrue(breaker.allows());
    breaker.failed();
    assertFalse(breaker.allows());
  }
}
