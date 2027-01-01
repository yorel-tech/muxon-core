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
package com.yorel.muxon.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The retry for when the containers' name service gives no answer. Needs no containers. */
class KeycloakRetryTest {

  private static final int HOST_NOT_FOUND = 6;

  @Test
  void asksAgainUntilTheNameIsFound() throws Exception {
    Iterator<Integer> exitCodes = List.of(HOST_NOT_FOUND, HOST_NOT_FOUND, 0).iterator();

    assertEquals(0, retry(exitCodes, 10));
  }

  @Test
  void givesUpAfterTheLastAttempt() throws Exception {
    Iterator<Integer> exitCodes = List.of(HOST_NOT_FOUND, HOST_NOT_FOUND, 0).iterator();

    assertEquals(HOST_NOT_FOUND, retry(exitCodes, 2));
  }

  @Test
  void doesNotRepeatARefusedSignIn() throws Exception {
    Iterator<Integer> exitCodes = List.of(22, 0).iterator();

    assertEquals(22, retry(exitCodes, 10));
  }

  private static int retry(Iterator<Integer> exitCodes, int attempts) throws Exception {
    return BaseIntegrationTest.retryWhile(
        code -> code == HOST_NOT_FOUND, exitCodes::next, attempts, Duration.ZERO);
  }
}
