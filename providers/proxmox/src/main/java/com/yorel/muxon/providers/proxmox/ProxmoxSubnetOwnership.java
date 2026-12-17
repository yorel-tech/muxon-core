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

import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ownership comments for Muxon-managed Proxmox SDN objects.
 *
 * <p>Every VNet Muxon creates carries an {@code alias} comment with the full Muxon provider, VPC,
 * and subnet ids. A same-name object is adopted only when its alias matches; anything else (absent
 * alias, foreign ids, unparseable text) is a hard collision that fails terminally — Muxon never
 * mutates or deletes a resource it cannot prove it owns.
 */
public final class ProxmoxSubnetOwnership {

  private static final Pattern ALIAS_PATTERN =
      Pattern.compile(
          "^muxon provider=([0-9a-fA-F-]{36}) vpc=([0-9a-fA-F-]{36}) subnet=([0-9a-fA-F-]{36})$");

  private ProxmoxSubnetOwnership() {}

  /** Builds the VNet {@code alias} comment for a Muxon subnet. */
  public static String aliasFor(UUID providerId, UUID vpcId, UUID subnetId) {
    if (providerId == null || vpcId == null || subnetId == null) {
      throw new IllegalArgumentException("provider, VPC, and subnet ids are required");
    }
    return "muxon provider=" + providerId + " vpc=" + vpcId + " subnet=" + subnetId;
  }

  /**
   * Whether {@code alias} proves Muxon ownership by this exact provider/subnet pair. The VPC id is
   * informational (subnet UUIDs are globally unique) and is not part of the match.
   */
  public static boolean ownedBy(String alias, UUID providerId, UUID subnetId) {
    Matcher matcher = alias == null ? null : ALIAS_PATTERN.matcher(alias.trim());
    if (matcher == null || !matcher.matches()) {
      return false;
    }
    return matcher.group(1).equalsIgnoreCase(providerId.toString())
        && matcher.group(3).equalsIgnoreCase(subnetId.toString());
  }

  /**
   * Fails terminally unless {@code alias} proves ownership. Call before adopting, updating, or
   * deleting any same-name VNet.
   *
   * @throws NetworkProviderException non-retryable {@code CONFLICT} with an actionable message
   */
  public static void requireOwned(String vnet, String alias, UUID providerId, UUID subnetId) {
    if (ownedBy(alias, providerId, subnetId)) {
      return;
    }
    String detail =
        alias == null || alias.isBlank()
            ? "VNet '"
                + vnet
                + "' exists with no Muxon ownership comment; "
                + "it is operator-managed and must be renamed or removed before subnet "
                + subnetId
                + " can use this name"
            : "VNet '"
                + vnet
                + "' is owned by another workload (alias: '"
                + alias.trim()
                + "'); "
                + "refusing to adopt it for subnet "
                + subnetId;
    throw new NetworkProviderException(ProviderErrorCategory.CONFLICT, detail);
  }
}
