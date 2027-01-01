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
package com.yorel.muxon.services.instances;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExpectedCopiesTest {

  @Test
  void oneOfEachWithoutASetting() {
    ExpectedCopies expected = new ExpectedCopies("");

    assertEquals(
        Map.of("core-services", 1, "orchestrator", 1, "console-proxy", 1), expected.services());
    assertEquals(1, expected.database());
    assertFalse(expected.severalCopies());
  }

  @Test
  void theSettingReplacesWhatItNames() {
    ExpectedCopies expected = new ExpectedCopies("core-services=2, orchestrator=2 ,database=3");

    assertEquals(
        Map.of("core-services", 2, "orchestrator", 2, "console-proxy", 1), expected.services());
    assertEquals(3, expected.database());
    assertTrue(expected.severalCopies());
  }

  @Test
  void aDatabaseWithReplicasIsEnoughToExpectRedundancy() {
    assertTrue(new ExpectedCopies("database=2").severalCopies());
  }

  @ParameterizedTest
  @ValueSource(strings = {"core-services", "core-services=", "core-services=two"})
  void aSettingThatCannotBeReadIsNamed(String setting) {
    var e = assertThrows(IllegalArgumentException.class, () -> new ExpectedCopies(setting));

    assertTrue(e.getMessage().contains("muxon.instances.expected"));
  }
}
