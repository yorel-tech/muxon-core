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
package com.yorel.muxon.services;

import com.yorel.muxon.db.placement.Guarantee;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reads and changes a stored VM spec as JSON, so that fields this code does not know about are
 * kept.
 */
public final class VmSpecs {

  private VmSpecs() {}

  /** The slot of a disk: its own {@code slot}, or else its position in the list. */
  static int slotOf(JsonNode disk, int index) {
    return disk.path("slot").asInt(index);
  }

  static ArrayNode disks(JsonNode spec) {
    return spec.path("storage").path("disks") instanceof ArrayNode disks ? disks : null;
  }

  /** The disk in this slot, or null. */
  static ObjectNode disk(JsonNode spec, int slot) {
    ArrayNode disks = disks(spec);
    for (int i = 0; disks != null && i < disks.size(); i++) {
      if (slotOf(disks.get(i), i) == slot && disks.get(i) instanceof ObjectNode disk) {
        return disk;
      }
    }
    return null;
  }

  /** Whether a disk or network card is still being added or removed. */
  static boolean hasDeviceChange(JsonNode spec) {
    for (JsonNode list :
        new JsonNode[] {spec.path("storage").path("disks"), spec.path("network").path("nics")}) {
      for (JsonNode device : list) {
        if (device.hasNonNull("state")) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether devices of the server are passed through to the VM. */
  static boolean hasDevices(JsonNode spec) {
    return !spec.path("devices").isEmpty();
  }

  /** Gives {@code to} the devices of {@code from}, and no others. */
  public static void copyDevices(JsonNode from, ObjectNode to) {
    if (hasDevices(from)) {
      to.set("devices", from.path("devices"));
    } else {
      to.remove("devices");
    }
  }

  /** Records what a resize applied. */
  public static void applyResize(
      ObjectNode spec, Integer cpus, Integer memoryMb, java.util.Map<Integer, Long> diskSizesMb) {
    if (cpus != null) {
      spec.withObjectProperty("compute").put("cpus", cpus.intValue());
    }
    if (memoryMb != null) {
      spec.withObjectProperty("compute").put("memorySizeMb", memoryMb.intValue());
    }
    lowerGuarantee(spec);
    diskSizesMb.forEach(
        (slot, size) -> {
          ObjectNode disk = disk(spec, slot);
          if (disk != null) {
            disk.put("sizeMb", size.longValue());
          }
        });
  }

  /** A VM cannot have more guaranteed than its size. */
  private static void lowerGuarantee(ObjectNode spec) {
    if (!(spec.path("compute") instanceof ObjectNode compute)) {
      return;
    }
    if (compute.hasNonNull(Guarantee.CPUS)
        && compute.path(Guarantee.CPUS).asDouble() > compute.path("cpus").asInt(0)) {
      compute.put(Guarantee.CPUS, compute.path("cpus").asInt(0));
    }
    if (compute.hasNonNull(Guarantee.MEMORY_MB)
        && compute.path(Guarantee.MEMORY_MB).asLong() > compute.path("memorySizeMb").asLong(0)) {
      compute.put(Guarantee.MEMORY_MB, compute.path("memorySizeMb").asLong(0));
    }
  }

  /**
   * The larger of two specs in every counted dimension, which is what a VM holds while it changes
   * from one to the other.
   */
  static ObjectNode largest(ObjectNode current, ObjectNode next) {
    ObjectNode result = next.deepCopy();
    for (String field : new String[] {"cpus", "memorySizeMb"}) {
      long size = current.path("compute").path(field).asLong(0);
      if (size > result.path("compute").path(field).asLong(0)) {
        result.withObjectProperty("compute").put(field, size);
      }
    }
    for (String field : new String[] {Guarantee.CPUS, Guarantee.MEMORY_MB}) {
      JsonNode guaranteed = current.path("compute").path(field);
      if (guaranteed.isNumber()
          && guaranteed.asDouble() > result.path("compute").path(field).asDouble(0)) {
        result.withObjectProperty("compute").set(field, guaranteed);
      }
    }
    ArrayNode currentDisks = disks(current);
    for (int i = 0; currentDisks != null && i < currentDisks.size(); i++) {
      JsonNode disk = currentDisks.get(i);
      ObjectNode kept = disk(result, slotOf(disk, i));
      if (kept == null) {
        ObjectNode copy = (ObjectNode) disk.deepCopy();
        copy.put("slot", slotOf(disk, i));
        result.withObjectProperty("storage").withArrayProperty("disks").add(copy);
      } else if (disk.path("sizeMb").asLong(0) > kept.path("sizeMb").asLong(0)) {
        kept.put("sizeMb", disk.path("sizeMb").asLong(0));
      }
    }
    return result;
  }
}
