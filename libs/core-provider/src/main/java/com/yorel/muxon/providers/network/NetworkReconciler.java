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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares desired SDN, node, NIC, firewall, and edge state with what the provider last reported. A
 * missing Muxon-owned object is repaired. An unowned or incompatible object is reported and left
 * unchanged.
 */
public final class NetworkReconciler {

  public enum Action {
    REPAIR,
    REPORT,
    LEAVE
  }

  public record Desired(
      String kind, String name, String ownerMarker, String spec, boolean safeToRecreate) {}

  public record Observed(String kind, String name, String ownerMarker, String spec) {}

  public record Decision(String kind, String name, Action action, String category) {}

  private NetworkReconciler() {}

  public static List<Decision> plan(List<Desired> desired, List<Observed> observed) {
    Map<String, Observed> byKey = new LinkedHashMap<>();
    if (observed != null) {
      for (Observed item : observed) {
        byKey.put(key(item.kind(), item.name()), item);
      }
    }
    List<Decision> decisions = new ArrayList<>();
    if (desired == null) {
      return decisions;
    }
    for (Desired item : desired) {
      Observed seen = byKey.get(key(item.kind(), item.name()));
      if (seen == null) {
        if (item.safeToRecreate()) {
          decisions.add(new Decision(item.kind(), item.name(), Action.REPAIR, "MISSING_OWNED"));
        } else {
          decisions.add(new Decision(item.kind(), item.name(), Action.REPORT, "MISSING_UNSAFE"));
        }
        continue;
      }
      if (!sameOwner(item.ownerMarker(), seen.ownerMarker())) {
        decisions.add(new Decision(item.kind(), item.name(), Action.LEAVE, "UNOWNED_COLLISION"));
        continue;
      }
      if (item.spec() != null && !item.spec().equals(seen.spec())) {
        decisions.add(new Decision(item.kind(), item.name(), Action.REPORT, "INCOMPATIBLE_DRIFT"));
      }
    }
    return List.copyOf(decisions);
  }

  private static boolean sameOwner(String desiredOwner, String observedOwner) {
    return desiredOwner != null && desiredOwner.equals(observedOwner);
  }

  private static String key(String kind, String name) {
    return kind + "\n" + name;
  }
}
