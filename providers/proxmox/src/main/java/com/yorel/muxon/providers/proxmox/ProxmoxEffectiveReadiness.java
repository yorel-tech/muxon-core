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

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime (effective) network readiness, derived separately from configured datacenter capability
 * flags.
 *
 * <p>Configured flags are upper bounds ("entitled"), while this derivation answers "healthy right
 * now": {@code public_ip_supported} additionally requires a usable fabric plus a present and
 * reachable edge; {@code vxlan_supported} additionally requires a usable fabric and a safe
 * underlay. Every {@code false} carries a human-readable reason so operators can distinguish "not
 * entitled" from "infrastructure unhealthy". OSS-unsupported modes (L7 LB, IPv6/dual-stack, HA
 * gateway, VPN, BGP, multi-region) stay false and are not modeled here.
 */
public final class ProxmoxEffectiveReadiness {

  private ProxmoxEffectiveReadiness() {}

  /** Effective flags plus the reasons behind every {@code false}. */
  public record EffectiveReadiness(
      boolean publicIpSupported, boolean vxlanSupported, List<String> reasons) {
    public EffectiveReadiness {
      reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }
  }

  /**
   * Derives effective readiness from configured (entitlement) flags and observed prerequisites.
   */
  public static EffectiveReadiness derive(
      boolean configuredPublicIp,
      boolean configuredVxlan,
      boolean fabricUsable,
      boolean underlayOk,
      boolean edgePresent,
      boolean edgeReachable) {
    List<String> reasons = new ArrayList<>();
    boolean publicIpSupported =
        configuredPublicIp && fabricUsable && edgePresent && edgeReachable;
    if (!configuredPublicIp) {
      reasons.add("public IP is not enabled in datacenter capabilities");
    }
    if (!fabricUsable) {
      reasons.add("fabric is not usable; public IP and VXLAN are unavailable until it validates");
    }
    if (!edgePresent) {
      reasons.add("no edge node is registered for this datacenter");
    } else if (!edgeReachable) {
      reasons.add("the registered edge node is unreachable");
    }
    boolean vxlanSupported = configuredVxlan && fabricUsable && underlayOk;
    if (!configuredVxlan) {
      reasons.add("VXLAN is not enabled in datacenter capabilities");
    }
    if (!underlayOk) {
      reasons.add("underlay prerequisites failed (reachability or MTU)");
    }
    return new EffectiveReadiness(publicIpSupported, vxlanSupported, reasons);
  }
}
