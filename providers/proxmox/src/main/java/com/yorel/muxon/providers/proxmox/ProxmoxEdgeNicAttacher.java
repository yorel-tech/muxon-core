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

import com.yorel.muxon.providers.network.EdgeAttachmentPlanner;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.NicSlot;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Plan;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Request;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Attaches a tenant NIC to a registered Proxmox edge VM.
 *
 * <p>Capacity is evaluated from the live QEMU config before any write. A plan that matches an
 * existing VNet, tagged NIC, or trunk VLAN performs no PUT, so retries do not duplicate devices.
 */
public final class ProxmoxEdgeNicAttacher {

  public Plan attach(ProxmoxApiClient client, String node, String vmId, Request request) {
    if (client == null || node == null || node.isBlank() || vmId == null || vmId.isBlank()) {
      throw new IllegalArgumentException("edge VM node and id are required");
    }
    String path = "/nodes/" + node + "/qemu/" + vmId + "/config";
    JsonNode config = client.get(path);
    Plan plan = EdgeAttachmentPlanner.plan(request, slots(config));
    if (plan.rejected()) {
      throw new IllegalStateException(plan.reason());
    }
    if ("NOOP".equals(plan.action())) {
      return plan;
    }
    client.putForm(path, Map.of("net" + plan.netIndex(), plan.device()));
    return plan;
  }

  private static List<NicSlot> slots(JsonNode config) {
    List<NicSlot> slots = new ArrayList<>();
    if (config == null || !config.isObject()) {
      return slots;
    }
    for (Map.Entry<String, JsonNode> entry : config.properties()) {
      String name = entry.getKey();
      if (!name.matches("net\\d+")) {
        continue;
      }
      JsonNode value = entry.getValue();
      if (value != null && value.isString()) {
        slots.add(new NicSlot(Integer.parseInt(name.substring(3)), value.stringValue()));
      }
    }
    slots.sort(Comparator.comparingInt(NicSlot::index));
    return slots;
  }
}
