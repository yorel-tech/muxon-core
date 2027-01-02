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
package com.yorel.muxon.services.placement;

import com.yorel.muxon.db.placement.PlacementStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The hardware that administrators describe for a datacenter. */
@Component
class DeviceTypeStore {

  /**
   * @param sources what the hypervisor calls it, for USB with {@code usb:} before it
   */
  record TypeRow(
      UUID id,
      UUID datacenterId,
      String name,
      String description,
      boolean usb,
      List<String> sources) {}

  record CpuTypeRow(
      String name,
      String description,
      String model,
      Set<String> flags,
      String vendor,
      boolean isDefault) {}

  private final JdbcTemplate db;

  DeviceTypeStore(JdbcTemplate db) {
    this.db = db;
  }

  /** Whether it exists. Also makes other changes of its types wait for this transaction. */
  boolean lockDatacenter(UUID datacenterId) {
    return !db.queryForList(
            "SELECT id FROM datacenters WHERE id = ? FOR NO KEY UPDATE", UUID.class, datacenterId)
        .isEmpty();
  }

  /** The CPU models that the hypervisor of at least one node knows. */
  List<String> cpuModels(UUID datacenterId) {
    return db.queryForList(
        "SELECT DISTINCT unnest(n.cpu_models) AS model FROM nodes n JOIN datacenters d"
            + " ON d.node_cluster_id = n.cluster_id WHERE d.id = ? ORDER BY model",
        String.class,
        datacenterId);
  }

  List<CpuTypeRow> cpuTypes(UUID datacenterId) {
    return db.query(
        "SELECT * FROM cpu_types WHERE datacenter_id = ? ORDER BY lower(name)",
        (row, i) ->
            new CpuTypeRow(
                row.getString("name"),
                row.getString("description"),
                row.getString("model"),
                Set.of((String[]) row.getArray("flags").getArray()),
                row.getString("vendor"),
                row.getBoolean("is_default")),
        datacenterId);
  }

  List<TypeRow> list(UUID datacenterId) {
    return db.query(
        "SELECT * FROM device_types WHERE datacenter_id = ? ORDER BY lower(name)",
        (row, i) -> type(row),
        datacenterId);
  }

  Optional<TypeRow> find(UUID datacenterId, UUID id) {
    return list(datacenterId).stream().filter(type -> type.id().equals(id)).findFirst();
  }

  private static TypeRow type(ResultSet row) throws SQLException {
    List<String> sources = new ArrayList<>();
    sources.add(row.getString("source"));
    sources.addAll(List.of((String[]) row.getArray("more_sources").getArray()));
    return new TypeRow(
        row.getObject("id", UUID.class),
        row.getObject("datacenter_id", UUID.class),
        row.getString("name"),
        row.getString("description"),
        "USB".equals(row.getString("kind")),
        List.copyOf(sources));
  }

  void insert(TypeRow type) {
    db.update(
        "INSERT INTO device_types (id, datacenter_id, name, description, kind, source, more_sources)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?)",
        type.id(),
        type.datacenterId(),
        type.name(),
        type.description(),
        type.usb() ? "USB" : "PCI",
        type.sources().getFirst(),
        more(type));
  }

  void update(TypeRow type) {
    db.update(
        "UPDATE device_types SET description = ?, source = ?, more_sources = ?, updated_at = now()"
            + " WHERE id = ?",
        type.description(),
        type.sources().getFirst(),
        more(type),
        type.id());
  }

  private static String[] more(TypeRow type) {
    return type.sources().stream().skip(1).toArray(String[]::new);
  }

  void delete(UUID id) {
    db.update("DELETE FROM device_types WHERE id = ?", id);
  }

  /** How many VMs have a device of each type, also those that have no node yet. */
  Map<UUID, Integer> vmsByType(UUID datacenterId) {
    Map<UUID, Integer> counts = new HashMap<>();
    db.query(
        "SELECT h.device_type_id, count(DISTINCT v.id) FROM vm_devices h"
            + " JOIN vms v ON v.id = h.vm_id JOIN device_types t ON t.id = h.device_type_id"
            + " WHERE t.datacenter_id = ? AND"
            + PlacementStore.EXISTS
            + "GROUP BY 1",
        row -> {
          counts.put(row.getObject(1, UUID.class), row.getInt(2));
        },
        datacenterId);
    return counts;
  }

  Map<UUID, String> vmNames(Collection<UUID> ids) {
    Map<UUID, String> names = new HashMap<>();
    if (!ids.isEmpty()) {
      db.query(
          "SELECT id, name FROM vms WHERE id = ANY (?)",
          row -> {
            names.put(row.getObject(1, UUID.class), row.getString(2));
          },
          (Object) ids.toArray(UUID[]::new));
    }
    return names;
  }
}
