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
package com.yorel.muxon.edge;

import java.security.cert.X509Certificate;
import java.util.Set;

/** Allowlist of client-certificate common names permitted to mutate the data plane. */
public final class EdgeIdentityGate {

  private final Set<String> trustedCommonNames;

  public EdgeIdentityGate(Set<String> trustedCommonNames) {
    if (trustedCommonNames == null || trustedCommonNames.isEmpty()) {
      throw new IllegalArgumentException("at least one trusted edge identity is required");
    }
    this.trustedCommonNames = Set.copyOf(trustedCommonNames);
  }

  /** Rejects a missing or unlisted caller before any dataplane call. */
  public void requireTrusted(String commonName) {
    if (commonName == null || commonName.isBlank() || !trustedCommonNames.contains(commonName)) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.UNTRUSTED, "edge identity is not trusted");
    }
  }

  /** CN from an X.509 subject, or null when the certificate has none. */
  public static String commonName(X509Certificate certificate) {
    if (certificate == null) {
      return null;
    }
    String dn = certificate.getSubjectX500Principal().getName();
    for (String part : dn.split(",")) {
      String trimmed = part.trim();
      if (trimmed.startsWith("CN=")) {
        return trimmed.substring(3);
      }
    }
    return null;
  }
}
