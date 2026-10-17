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
package com.yorel.muxon.providers.proxmox;

/**
 * Minimum-version gate for Proxmox VE clusters.
 *
 * <p>Muxon requires PVE 8+ because the SDN stack ({@code /cluster/sdn/*}, EVPN controller,
 * IPAM/DHCP options) and the cluster firewall group API used by security groups are only stable
 * from 8.0 onward. Older clusters fail closed with a clear message instead of half-working.
 */
public final class ProxmoxCompatibility {

  /** Minimum supported Proxmox VE major.minor. */
  public static final int MINIMUM_MAJOR = 8;

  public static final int MINIMUM_MINOR = 0;

  private ProxmoxCompatibility() {}

  /** Parsed {@code major.minor[.patch]} PVE version. */
  public record ProxmoxVersion(int major, int minor, int patch, String raw) {

    /** Parses strings like {@code "8.2.4"} or {@code "8.2"}; rejects anything else. */
    public static ProxmoxVersion parse(String raw) {
      if (raw == null || raw.isBlank()) {
        throw new IllegalArgumentException("Proxmox version is required");
      }
      String[] parts = raw.trim().split("\\.", -1);
      if (parts.length < 2 || parts.length > 3) {
        throw new IllegalArgumentException("Unparseable Proxmox version: " + raw);
      }
      try {
        int major = Integer.parseInt(parts[0]);
        int minor = Integer.parseInt(parts[1]);
        int patch = parts.length == 3 ? Integer.parseInt(parts[2]) : 0;
        if (major < 0 || minor < 0 || patch < 0) {
          throw new IllegalArgumentException("Unparseable Proxmox version: " + raw);
        }
        return new ProxmoxVersion(major, minor, patch, raw.trim());
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("Unparseable Proxmox version: " + raw, e);
      }
    }

    public boolean meetsMinimum() {
      return major > MINIMUM_MAJOR
          || (major == MINIMUM_MAJOR && minor >= MINIMUM_MINOR);
    }

    @Override
    public String toString() {
      return raw;
    }
  }

  /**
   * Queries {@code GET /version} and throws a non-retryable {@link ProxmoxApiException} when the
   * cluster is below the minimum; returns the parsed version otherwise.
   */
  public static ProxmoxVersion requireMinimum(ProxmoxApiClient client) {
    if (client == null) {
      throw new IllegalArgumentException("ProxmoxApiClient is required");
    }
    String raw = client.get("/version").path("version").asText(null);
    if (raw == null || raw.isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR,
          -1,
          "Proxmox /version response carries no version field");
    }
    ProxmoxVersion version;
    try {
      version = ProxmoxVersion.parse(raw);
    } catch (IllegalArgumentException e) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox version unreadable: " + raw, e);
    }
    if (!version.meetsMinimum()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.INVALID_REQUEST,
          -1,
          "Proxmox VE "
              + version
              + " is below the minimum supported version "
              + MINIMUM_MAJOR
              + "."
              + MINIMUM_MINOR
              + "; upgrade the cluster before attaching it");
    }
    return version;
  }
}
