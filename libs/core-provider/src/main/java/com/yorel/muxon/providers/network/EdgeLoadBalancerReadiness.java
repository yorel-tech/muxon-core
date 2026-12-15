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

import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Decides whether an L4 load balancer may become active. OSS accepts TCP and UDP only. HTTP and
 * other L7 protocols stay inactive; those belong to Enterprise.
 */
public final class EdgeLoadBalancerReadiness {

  public static final Set<String> L4_PROTOCOLS = Set.of("TCP", "UDP");

  private EdgeLoadBalancerReadiness() {}

  public record Assessment(boolean active, List<String> errors) {}

  public static Assessment evaluate(EdgeLoadBalancer loadBalancer, int maxListeners) {
    List<String> errors = new ArrayList<>();
    if (loadBalancer == null) {
      errors.add("load balancer is missing");
      return new Assessment(false, List.copyOf(errors));
    }
    if (loadBalancer.listeners().isEmpty()) {
      errors.add("load balancer has no listeners");
    }
    if (loadBalancer.listeners().size() > maxListeners) {
      errors.add("listener count exceeds edge capacity");
    }
    String frontend = loadBalancer.frontendIp();
    if (frontend == null || frontend.isBlank()) {
      errors.add("frontend address is unavailable");
    }
    if ("INTERNET_FACING".equals(loadBalancer.scheme())
        && (frontend == null || frontend.isBlank())) {
      errors.add("internet-facing load balancer requires a floating IP");
    }
    for (EdgeListener listener : loadBalancer.listeners()) {
      String protocol = listener.protocol() == null ? "" : listener.protocol().toUpperCase();
      if (!L4_PROTOCOLS.contains(protocol)) {
        errors.add("OSS load balancers support TCP and UDP, not " + listener.protocol());
      }
      if (listener.port() < 1 || listener.port() > 65535) {
        errors.add("listener port is invalid");
      }
      for (EdgeTarget target : listener.targets()) {
        if (target.ipAddress() == null || target.ipAddress().isBlank()) {
          errors.add("target address is invalid");
        }
        if (target.port() < 1 || target.port() > 65535) {
          errors.add("target port is invalid");
        }
        if (target.weight() < 0) {
          errors.add("target weight is invalid");
        }
      }
    }
    return new Assessment(errors.isEmpty(), List.copyOf(errors));
  }

  /** Active only when validation passes. Anything else stays pending. */
  public static String status(Assessment assessment) {
    return assessment != null && assessment.active() ? "ACTIVE" : "PENDING";
  }
}
