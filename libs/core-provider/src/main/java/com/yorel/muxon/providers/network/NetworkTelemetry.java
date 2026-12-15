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
package com.yorel.muxon.providers.network;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Structured network diagnostics. Details are redacted before they are stored or logged. */
public final class NetworkTelemetry {

  private static final Pattern SECRET =
      Pattern.compile(
          "(?i)(password|passwd|token|secret|ticket|api_key|apikey|pveauthcookie|authorization)\\s*[=:]\\s*\\S+");
  private static final Pattern PRIVATE_KEY =
      Pattern.compile("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----");

  private final List<Sample> samples = new ArrayList<>();

  public record Sample(
      String name,
      UUID providerId,
      String resourceId,
      String category,
      long value,
      String detail) {}

  public synchronized Sample record(
      String name, UUID providerId, String resourceId, String category, long value, String detail) {
    Sample sample = new Sample(name, providerId, resourceId, category, value, redact(detail));
    samples.add(sample);
    return sample;
  }

  public synchronized List<Sample> samples() {
    return List.copyOf(samples);
  }

  public static String logLine(Sample sample) {
    return "name="
        + sample.name()
        + " provider="
        + sample.providerId()
        + " resource="
        + sample.resourceId()
        + " category="
        + sample.category()
        + " value="
        + sample.value()
        + " detail="
        + sample.detail();
  }

  public static String redact(String detail) {
    if (detail == null || detail.isBlank()) {
      return "";
    }
    String redacted = PRIVATE_KEY.matcher(detail).replaceAll("***");
    return SECRET.matcher(redacted).replaceAll("$1=***");
  }
}
