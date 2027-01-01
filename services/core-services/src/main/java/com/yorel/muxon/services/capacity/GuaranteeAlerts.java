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
package com.yorel.muxon.services.capacity;

import com.yorel.muxon.db.placement.Capacity;
import com.yorel.muxon.db.placement.Guarantee;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.services.alerts.AlertCondition;
import com.yorel.muxon.services.alerts.AlertConditionSource;
import com.yorel.muxon.services.alerts.AlertRule;
import com.yorel.muxon.services.alerts.AlertSeverity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Finds datacenters that guarantee more than their servers have, for example after one is gone. */
@Component
class GuaranteeAlerts implements AlertConditionSource {

  private final JdbcTemplate db;
  private final PlacementStore store;

  GuaranteeAlerts(JdbcTemplate db, PlacementStore store) {
    this.db = db;
    this.store = store;
  }

  private record Datacenter(UUID id, String name) {}

  @Override
  public List<AlertCondition> current(Instant now) {
    List<AlertCondition> found = new ArrayList<>();
    db.query(
            "SELECT id, name FROM datacenters d WHERE EXISTS (SELECT 1 FROM"
                + " tenant_datacenter_grants g WHERE g.datacenter_id = d.id"
                + " AND g.guaranteed_cpu_percent + g.guaranteed_memory_percent > 0)",
            (row, i) -> new Datacenter(row.getObject("id", UUID.class), row.getString("name")))
        .forEach(datacenter -> check(datacenter, found));
    return found;
  }

  private void check(Datacenter datacenter, List<AlertCondition> found) {
    Guarantee missing = new Capacity(store.capacityOf(datacenter.id())).missing();
    List<String> amounts = new ArrayList<>();
    if (missing.memoryMb() > 0) {
      amounts.add(CapacityText.missingMemory(missing.memoryMb()));
    }
    if (missing.cpus() > 0) {
      amounts.add(CapacityText.cpus(missing.cpus()));
    }
    if (!amounts.isEmpty()) {
      found.add(
          AlertCondition.of(
              AlertRule.GUARANTEES_NOT_COVERED,
              AlertSeverity.WARNING,
              "DATACENTER",
              datacenter.id(),
              datacenter.name(),
              "Datacenter %s guarantees more to tenants than its servers have. Missing: %s"
                  .formatted(datacenter.name(), String.join(" and ", amounts))));
    }
  }
}
