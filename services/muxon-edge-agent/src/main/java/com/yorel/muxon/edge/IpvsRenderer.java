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

import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** IPVS virtual services for one edge generation. Weight zero targets are left out. */
public final class IpvsRenderer {

  private IpvsRenderer() {}

  public record RealServer(String address, int port, int weight) {}

  public record VirtualService(String protocol, String address, int port, List<RealServer> reals) {
    public VirtualService {
      reals = reals == null ? List.of() : List.copyOf(reals);
    }

    public String key() {
      return protocol + " " + address + ":" + port;
    }
  }

  public static List<VirtualService> render(List<EdgeDesiredState> states) {
    List<VirtualService> services = new ArrayList<>();
    if (states == null) {
      return services;
    }
    for (EdgeDesiredState state : states) {
      if (state == null) {
        continue;
      }
      for (EdgeLoadBalancer lb : state.loadBalancers()) {
        services.addAll(services(lb));
      }
    }
    services.sort(Comparator.comparing(VirtualService::key));
    return List.copyOf(services);
  }

  private static List<VirtualService> services(EdgeLoadBalancer lb) {
    if (lb.frontendIp() == null || lb.frontendIp().isBlank()) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "load balancer frontend address is required");
    }
    List<VirtualService> services = new ArrayList<>();
    for (EdgeListener listener : lb.listeners()) {
      String protocol = protocol(listener.protocol());
      List<RealServer> reals = new ArrayList<>();
      for (EdgeTarget target : listener.targets()) {
        if (target.weight() <= 0) {
          continue;
        }
        if (target.ipAddress() == null || target.ipAddress().isBlank()) {
          throw new EdgeAgentException(
              EdgeAgentException.Reason.INVALID, "load balancer target address is required");
        }
        int port = target.port() > 0 ? target.port() : listener.targetPort();
        reals.add(new RealServer(target.ipAddress(), port, target.weight()));
      }
      reals.sort(Comparator.comparing(real -> real.address() + ":" + real.port()));
      services.add(new VirtualService(protocol, lb.frontendIp(), listener.port(), reals));
    }
    return services;
  }

  private static String protocol(String protocol) {
    String value = protocol == null ? "" : protocol.toUpperCase();
    if (!"TCP".equals(value) && !"UDP".equals(value)) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID,
          "OSS load balancers support TCP and UDP, not " + protocol);
    }
    return value;
  }
}
