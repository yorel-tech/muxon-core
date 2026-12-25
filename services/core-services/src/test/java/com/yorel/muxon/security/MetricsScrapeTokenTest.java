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
package com.yorel.muxon.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class MetricsScrapeTokenTest {

  private static int status(String configured, String header) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/prometheus");
    if (header != null) {
      request.addHeader("Authorization", header);
    }
    MockHttpServletResponse response = new MockHttpServletResponse();
    new MetricsScrapeSecurityConfig.TokenFilter(configured)
        .doFilter(request, response, new MockFilterChain());
    return response.getStatus();
  }

  @ParameterizedTest
  @CsvSource(
      value = {"abc|Bearer abc|200", "abc|Bearer abd|401", "abc|abc|401", "abc|NONE|401"},
      delimiter = '|',
      nullValues = "NONE")
  void onlyTheConfiguredTokenReads(String configured, String header, int expected)
      throws Exception {
    assertEquals(expected, status(configured, header));
  }

  @Test
  void withoutAConfiguredTokenNothingReads() throws Exception {
    assertEquals(401, status("", "Bearer "));
    assertEquals(401, status("", null));
  }
}
