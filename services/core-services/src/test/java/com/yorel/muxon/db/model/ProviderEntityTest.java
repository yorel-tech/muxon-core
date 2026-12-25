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
package com.yorel.muxon.db.model;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ProviderEntityTest {

  @Test
  void jsonDoesNotContainTheCredentials() {
    ProviderEntity provider = new ProviderEntity();
    provider.setEndpoint("https://pve.example.net:8006");
    provider.setCredentials(Map.of("password", "s3cret"));

    String json = new ObjectMapper().writeValueAsString(provider);

    assertTrue(json.contains("pve.example.net"), json);
    assertFalse(json.contains("s3cret"), json);
    assertFalse(json.contains("credentials"), json);
  }
}
