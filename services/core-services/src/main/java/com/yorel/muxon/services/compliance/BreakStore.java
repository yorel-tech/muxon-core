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
package com.yorel.muxon.services.compliance;

import com.yorel.muxon.db.placement.Compliance.Break;
import com.yorel.muxon.db.placement.Compliance.RuleKind;
import com.yorel.muxon.db.placement.PlacementStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Remembers since when a VM breaks a rule, and how it came about. */
@Repository
class BreakStore {

  /** What came last before the rule was broken. */
  enum Cause {
    MOVED_OUTSIDE,
    POLICY_CHANGED,
    GROUP_CHANGED,
    UNKNOWN
  }

  record Key(UUID vmId, RuleKind kind, UUID ruleId) {
    static Key of(UUID vmId, Break broken) {
      return new Key(vmId, broken.kind(), broken.ruleId());
    }
  }

  /**
   * @param moveId the move outside Muxon, if that was the cause
   */
  record Known(Instant since, Cause cause, UUID moveId) {}

  record Mobility(boolean stopped, boolean movesWhileRunning, boolean moving) {
    static final Mobility NONE = new Mobility(false, true, false);
  }

  private final JdbcTemplate db;

  BreakStore(JdbcTemplate db) {
    this.db = db;
  }

  Map<UUID, Mobility> mobility(UUID datacenterId) {
    Map<UUID, Mobility> found = new HashMap<>();
    db.query(
        "SELECT v.id, v.status::text = 'STOPPED' AS stopped,"
            + " v.move_while_running AND NOT EXISTS (SELECT 1 FROM vm_devices h"
            + "   WHERE h.vm_id = v.id) AS while_running,"
            + " EXISTS (SELECT 1 FROM vm_moves m WHERE m.vm_id = v.id"
            + "   AND m.state IN ('WAITING', 'RUNNING')) AS moving"
            + " FROM vms v JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " WHERE g.datacenter_id = ? AND v.status::text <> 'DELETED'",
        row -> {
          found.put(
              row.getObject("id", UUID.class),
              new Mobility(
                  row.getBoolean("stopped"),
                  row.getBoolean("while_running"),
                  row.getBoolean("moving")));
        },
        datacenterId);
    return found;
  }

  List<UUID> datacentersWithRules() {
    return db.queryForList(
        "SELECT d.id FROM datacenters d WHERE"
            + " EXISTS (SELECT 1 FROM placement_policies p WHERE p.datacenter_id = d.id)"
            + " OR EXISTS (SELECT 1 FROM vms v JOIN tenant_datacenter_grants g"
            + "   ON g.id = v.tenant_datacenter_grant_id WHERE g.datacenter_id = d.id AND"
            + "   (v.placement_group_id IS NOT NULL OR v.cpu_type_id IS NOT NULL"
            + "     OR EXISTS (SELECT 1 FROM placement_breaks b WHERE b.vm_id = v.id)) AND"
            + PlacementStore.EXISTS
            + ") ORDER BY d.name",
        UUID.class);
  }

  /** Writes down what is new and forgets what is over. */
  @Transactional
  public Map<Key, Known> remember(UUID datacenterId, Map<UUID, List<Break>> found) {
    Map<Key, Known> before = stored(datacenterId);
    Map<Key, Known> now = new HashMap<>();
    found.forEach(
        (vmId, all) ->
            all.forEach(
                broken -> {
                  Key key = Key.of(vmId, broken);
                  Known known = before.get(key);
                  now.put(key, known != null ? known : add(key, before));
                }));
    before.keySet().stream()
        .filter(key -> !now.containsKey(key))
        .forEach(
            key ->
                db.update(
                    "DELETE FROM placement_breaks"
                        + " WHERE vm_id = ? AND rule_kind = ? AND rule_id = ?",
                    key.vmId(),
                    key.kind().name(),
                    key.ruleId()));
    return now;
  }

  private Map<Key, Known> stored(UUID datacenterId) {
    Map<Key, Known> stored = new HashMap<>();
    db.query(
        "SELECT b.* FROM placement_breaks b JOIN vms v ON v.id = b.vm_id"
            + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " WHERE g.datacenter_id = ?",
        row -> {
          stored.put(
              new Key(
                  row.getObject("vm_id", UUID.class),
                  RuleKind.valueOf(row.getString("rule_kind")),
                  row.getObject("rule_id", UUID.class)),
              known(row));
        },
        datacenterId);
    return stored;
  }

  private static Known known(ResultSet row) throws SQLException {
    return new Known(
        row.getTimestamp("since").toInstant(),
        Cause.valueOf(row.getString("cause")),
        row.getObject("move_id", UUID.class));
  }

  private Known add(Key key, Map<Key, Known> before) {
    Known known =
        before.entrySet().stream()
            // Another VM of the group is easier to move now. The group is broken since then.
            .filter(
                entry ->
                    key.kind() == RuleKind.GROUP
                        && entry.getKey().kind() == RuleKind.GROUP
                        && entry.getKey().ruleId().equals(key.ruleId()))
            .map(Map.Entry::getValue)
            .findFirst()
            .orElseGet(() -> explain(key));
    db.update(
        "INSERT INTO placement_breaks (vm_id, rule_kind, rule_id, cause, move_id, since)"
            + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
        key.vmId(),
        key.kind().name(),
        key.ruleId(),
        known.cause().name(),
        known.moveId(),
        Timestamp.from(known.since()));
    return known;
  }

  private record Event(Instant at, Cause cause, UUID moveId) {}

  /** The last thing that happened to the VM, its group or the rule is what broke it. */
  private Known explain(Key key) {
    Event moved =
        db
            .query(
                "SELECT m.id, m.cause, m.ended_at FROM vm_moves m WHERE m.state = 'DONE'"
                    + " AND (m.vm_id = ? OR m.vm_id IN"
                    + "   (SELECT id FROM vms WHERE placement_group_id = ?))"
                    + " ORDER BY m.ended_at DESC LIMIT 1",
                (row, i) -> {
                  boolean outside = "OUTSIDE".equals(row.getString("cause"));
                  return new Event(
                      row.getTimestamp("ended_at").toInstant(),
                      outside ? Cause.MOVED_OUTSIDE : Cause.UNKNOWN,
                      outside ? row.getObject("id", UUID.class) : null);
                },
                key.vmId(),
                key.ruleId())
            .stream()
            .findFirst()
            .orElse(null);
    Event changed = ruleChange(key);
    Event last =
        moved == null || (changed != null && changed.at().isAfter(moved.at())) ? changed : moved;
    return last == null || last.cause() == Cause.UNKNOWN
        ? new Known(Instant.now(), Cause.UNKNOWN, null)
        : new Known(last.at(), last.cause(), last.moveId());
  }

  /** When the rule was changed after the VM was created, or null. */
  private Event ruleChange(Key key) {
    if (key.kind() == RuleKind.CPU_TYPE) {
      return null;
    }
    boolean group = key.kind() == RuleKind.GROUP;
    return db
        .query(
            group
                ? "SELECT p.updated_at AS at FROM placement_groups p, vms v"
                    + " WHERE p.id = ? AND v.id = ? AND p.updated_at > v.created_at"
                : "SELECT GREATEST(p.updated_at, h.updated_at) AS at FROM placement_policies p"
                    + " JOIN host_groups h ON h.id = p.host_group_id, vms v"
                    + " WHERE p.id = ? AND v.id = ?"
                    + " AND GREATEST(p.updated_at, h.updated_at) > v.created_at",
            (row, i) ->
                new Event(
                    row.getTimestamp("at").toInstant(),
                    group ? Cause.GROUP_CHANGED : Cause.POLICY_CHANGED,
                    null),
            key.ruleId(),
            key.vmId())
        .stream()
        .findFirst()
        .orElse(null);
  }
}
