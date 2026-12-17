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

import com.yorel.muxon.edge.IpvsRenderer.RealServer;
import com.yorel.muxon.edge.IpvsRenderer.VirtualService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Diffs two IPVS generations. The plan edits only virtual services from the previous Muxon
 * generation. It never clears the IPVS table.
 */
public final class IpvsPlanner {

  private IpvsPlanner() {}

  public static List<List<String>> plan(
      List<VirtualService> previous, List<VirtualService> desired) {
    Map<String, VirtualService> before = index(previous);
    Map<String, VirtualService> after = index(desired);
    List<List<String>> commands = new ArrayList<>();
    for (VirtualService service : before.values()) {
      if (!after.containsKey(service.key())) {
        commands.add(argv("-D", service));
      }
    }
    for (VirtualService service : after.values()) {
      VirtualService existing = before.get(service.key());
      if (existing == null) {
        commands.add(argv("-A", service, "-s", "wrr"));
        for (RealServer real : service.reals()) {
          commands.add(real(service, "-a", real));
        }
        continue;
      }
      Map<String, RealServer> oldReals = reals(existing);
      Map<String, RealServer> newReals = reals(service);
      for (RealServer real : oldReals.values()) {
        if (!newReals.containsKey(realKey(real))) {
          commands.add(
              List.of("ipvsadm", "-d", flag(service), endpoint(service), "-r", endpoint(real)));
        }
      }
      for (RealServer real : newReals.values()) {
        RealServer prior = oldReals.get(realKey(real));
        if (prior == null) {
          commands.add(real(service, "-a", real));
        } else if (prior.weight() != real.weight()) {
          commands.add(real(service, "-e", real));
        }
      }
    }
    return List.copyOf(commands);
  }

  private static Map<String, VirtualService> index(List<VirtualService> services) {
    Map<String, VirtualService> index = new LinkedHashMap<>();
    if (services == null) {
      return index;
    }
    for (VirtualService service : services) {
      index.put(service.key(), service);
    }
    return index;
  }

  private static Map<String, RealServer> reals(VirtualService service) {
    Map<String, RealServer> reals = new LinkedHashMap<>();
    for (RealServer real : service.reals()) {
      reals.put(realKey(real), real);
    }
    return reals;
  }

  private static String realKey(RealServer real) {
    return real.address() + ":" + real.port();
  }

  private static List<String> argv(String action, VirtualService service, String... extra) {
    List<String> argv = new ArrayList<>();
    argv.add("ipvsadm");
    argv.add(action);
    argv.add(flag(service));
    argv.add(endpoint(service));
    argv.addAll(List.of(extra));
    return List.copyOf(argv);
  }

  private static List<String> real(VirtualService service, String action, RealServer real) {
    return List.of(
        "ipvsadm",
        action,
        flag(service),
        endpoint(service),
        "-r",
        endpoint(real),
        "-m",
        "-w",
        Integer.toString(real.weight()));
  }

  private static String flag(VirtualService service) {
    return "UDP".equals(service.protocol()) ? "-u" : "-t";
  }

  private static String endpoint(VirtualService service) {
    return service.address() + ":" + service.port();
  }

  private static String endpoint(RealServer real) {
    return real.address() + ":" + real.port();
  }
}
