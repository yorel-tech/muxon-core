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
package com.yorel.muxon.services.leases;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Reads and writes the lease tables. */
@Component
public class LeaseStore {

  private static final String SELECT =
      "SELECT l.*, g.tenant_id FROM leases l"
          + " LEFT JOIN vms v ON v.id = l.vm_id"
          + " LEFT JOIN stack s ON s.id = l.stack_id"
          + " JOIN tenant_datacenter_grants g"
          + " ON g.id = COALESCE(v.tenant_datacenter_grant_id, s.tenant_datacenter_grant_id)";

  private final JdbcTemplate db;

  public LeaseStore(JdbcTemplate db) {
    this.db = db;
  }

  /** A VM that the lease job may act on. */
  record LeasedVm(UUID id, UUID tenantId) {}

  /** A notice that is due, with what its email needs. The recipient is null when unknown. */
  record DueNotice(
      UUID id,
      String kind,
      Instant about,
      int attempts,
      Lease lease,
      String targetName,
      String tenantName,
      String recipient) {}

  public Optional<Lease> find(LeaseTarget target) {
    return db
        .query(SELECT + " WHERE l." + column(target) + " = ?", LeaseStore::toLease, target.id())
        .stream()
        .findFirst();
  }

  /** The lease a VM follows: its stack's if the stack has one, otherwise its own. */
  public Optional<Lease> findEffective(UUID vmId, UUID stackId) {
    return db
        .query(
            SELECT + " WHERE l.vm_id = ? OR l.stack_id = ? ORDER BY l.stack_id NULLS LAST LIMIT 1",
            LeaseStore::toLease,
            vmId,
            stackId)
        .stream()
        .findFirst();
  }

  public List<Lease> findAll(Collection<UUID> vmIds, Collection<UUID> stackIds) {
    if (vmIds.isEmpty() && stackIds.isEmpty()) {
      return List.of();
    }
    return db.query(
        SELECT + " WHERE l.vm_id = ANY (?) OR l.stack_id = ANY (?)",
        LeaseStore::toLease,
        vmIds.toArray(UUID[]::new),
        stackIds.toArray(UUID[]::new));
  }

  /** Every lease that ends before this time. */
  List<Lease> findExpiringBefore(Instant time) {
    return db.query(
        SELECT + " WHERE l.expires_at < ? ORDER BY l.expires_at",
        LeaseStore::toLease,
        Timestamp.from(time));
  }

  /** Sets the date, and counts a renewal when an earlier date was there. */
  void save(LeaseTarget target, Instant expiresAt, UUID setBy, Instant now) {
    String column = column(target);
    db.update(
        "INSERT INTO leases ("
            + column
            + ", expires_at, set_at, set_by, created_at) VALUES (?, ?, ?, ?, ?)"
            + " ON CONFLICT ("
            + column
            + ") DO UPDATE SET renewals = leases.renewals"
            + " + CASE WHEN EXCLUDED.expires_at > leases.expires_at THEN 1 ELSE 0 END,"
            + " expires_at = EXCLUDED.expires_at, set_at = EXCLUDED.set_at,"
            + " set_by = EXCLUDED.set_by",
        target.id(),
        Timestamp.from(expiresAt),
        Timestamp.from(now),
        setBy,
        Timestamp.from(now));
  }

  /**
   * Gives a date to every stack and VM of a tenant that has none. A stack in which a VM has its own
   * date is left alone, because the date of the stack would replace it; its other VMs get their
   * own.
   *
   * @return how many stacks and VMs got a date
   */
  int saveWhereMissing(UUID tenantId, Instant expiresAt, UUID setBy, Instant now) {
    int stacks =
        db.update(
            "INSERT INTO leases (stack_id, expires_at, set_at, set_by, created_at)"
                + " SELECT s.id, ?, ?, ?, ? FROM stack s"
                + " JOIN tenant_datacenter_grants g ON g.id = s.tenant_datacenter_grant_id"
                + " WHERE g.tenant_id = ? AND s.status <> 'DELETING'"
                + " AND NOT EXISTS (SELECT 1 FROM leases l JOIN vms v ON v.id = l.vm_id"
                + " WHERE v.stack_id = s.id)"
                + " ON CONFLICT DO NOTHING",
            Timestamp.from(expiresAt),
            Timestamp.from(now),
            setBy,
            Timestamp.from(now),
            tenantId);
    int vms =
        db.update(
            "INSERT INTO leases (vm_id, expires_at, set_at, set_by, created_at)"
                + " SELECT v.id, ?, ?, COALESCE(v.created_by, ?), ? FROM vms v"
                + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
                + " WHERE g.tenant_id = ? AND v.status NOT IN ('DELETED', 'DELETING')"
                + " AND NOT EXISTS (SELECT 1 FROM leases l WHERE l.stack_id = v.stack_id)"
                + " ON CONFLICT DO NOTHING",
            Timestamp.from(expiresAt),
            Timestamp.from(now),
            setBy,
            Timestamp.from(now),
            tenantId);
    return stacks + vms;
  }

  void delete(LeaseTarget target) {
    db.update("DELETE FROM leases WHERE " + column(target) + " = ?", target.id());
  }

  /** The stack's lease takes over from those of its VMs. */
  void deleteOfVmsInStack(UUID stackId) {
    db.update("DELETE FROM leases WHERE vm_id IN (SELECT id FROM vms WHERE stack_id = ?)", stackId);
  }

  /** Removes the leases of VMs that are deleted and of stacks that are being deleted. */
  void deleteOfDeletedTargets() {
    db.update(
        "DELETE FROM leases l USING vms v WHERE v.id = l.vm_id"
            + " AND v.status IN ('DELETED', 'DELETING')");
    db.update(
        "DELETE FROM leases l USING stack s WHERE s.id = l.stack_id AND s.status = 'DELETING'");
  }

  /**
   * The running VMs of a lease that nothing is being done to. A VM whose last stop is recent is
   * left out, so that a stop that fails is not repeated every minute.
   */
  List<LeasedVm> findVmsToStop(LeaseTarget target, Instant now, Duration retryAfter) {
    return db.query(
        vmsOf(target)
            + " AND v.status = 'ACTIVE' AND NOT EXISTS (SELECT 1 FROM jobs j"
            + " WHERE j.target_entity_id = v.id AND (j.status IN ('PENDING', 'RUNNING')"
            + " OR (j.job_type = 'VM_STOP' AND j.created_at > ?)))",
        (row, i) -> new LeasedVm(row.getObject("id", UUID.class), target.tenantId()),
        target.id(),
        Timestamp.from(now.minus(retryAfter)));
  }

  /** The VMs of a lease that are not running and can be deleted. */
  List<LeasedVm> findVmsToDelete(LeaseTarget target, Instant now, Duration retryAfter) {
    return db.query(
        vmsOf(target)
            + " AND v.status IN ('STOPPED', 'SUSPENDED', 'ERROR')"
            + " AND NOT EXISTS (SELECT 1 FROM jobs j"
            + " WHERE j.target_entity_id = v.id AND (j.status IN ('PENDING', 'RUNNING')"
            + " OR (j.job_type = 'VM_DELETE' AND j.created_at > ?)))",
        (row, i) -> new LeasedVm(row.getObject("id", UUID.class), target.tenantId()),
        target.id(),
        Timestamp.from(now.minus(retryAfter)));
  }

  /** Queues a notice, unless the same one was queued before. */
  void queueNotice(UUID leaseId, String kind, Instant about, Duration lead, Instant now) {
    db.update(
        "INSERT INTO lease_notices (lease_id, kind, about, lead_minutes, next_attempt_at,"
            + " created_at) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
        leaseId,
        kind,
        Timestamp.from(about),
        lead.toMinutes(),
        Timestamp.from(now),
        Timestamp.from(now));
  }

  /** The deletion time that was announced, unless it is before the one that now applies. */
  Optional<Instant> findAnnouncedDeletion(UUID leaseId, Instant deletesAt) {
    return db
        .query(
            "SELECT about FROM lease_notices WHERE lease_id = ? AND kind = 'DELETING'"
                + " AND about >= ? ORDER BY about LIMIT 1",
            (row, i) -> row.getTimestamp("about").toInstant(),
            leaseId,
            Timestamp.from(deletesAt))
        .stream()
        .findFirst();
  }

  List<DueNotice> findDueNotices(Instant now) {
    return db.query(
        "SELECT l.*, g.tenant_id, n.id AS notice_id, n.kind, n.about, n.attempts,"
            + " COALESCE(v.name, s.name) AS target_name, t.name AS tenant_name, u.email"
            + " FROM lease_notices n JOIN leases l ON l.id = n.lease_id"
            + " LEFT JOIN vms v ON v.id = l.vm_id"
            + " LEFT JOIN stack s ON s.id = l.stack_id"
            + " JOIN tenant_datacenter_grants g"
            + " ON g.id = COALESCE(v.tenant_datacenter_grant_id, s.tenant_datacenter_grant_id)"
            + " JOIN tenants t ON t.id = g.tenant_id"
            + " LEFT JOIN idp_users u ON u.id = l.set_by"
            + " WHERE n.status = 'PENDING' AND n.next_attempt_at <= ?"
            + " ORDER BY n.created_at LIMIT 50",
        (row, i) ->
            new DueNotice(
                row.getObject("notice_id", UUID.class),
                row.getString("kind"),
                row.getTimestamp("about").toInstant(),
                row.getInt("attempts"),
                toLease(row, i),
                row.getString("target_name"),
                row.getString("tenant_name"),
                row.getString("email")),
        Timestamp.from(now));
  }

  void finishNotice(UUID id, String status, String error) {
    db.update(
        "UPDATE lease_notices SET status = ?, last_error = ? WHERE id = ?", status, error, id);
  }

  void retryNotice(UUID id, int attempts, String error, Instant next) {
    db.update(
        "UPDATE lease_notices SET attempts = ?, last_error = ?, next_attempt_at = ? WHERE id = ?",
        attempts,
        error,
        Timestamp.from(next),
        id);
  }

  /** Whether the caller is the one copy of Core that runs the lease job until this time. */
  boolean claimRun(Instant now, Instant until) {
    return db.update(
            "UPDATE lease_job_claims SET claimed_until = ? WHERE id = 1 AND claimed_until <= ?",
            Timestamp.from(until),
            Timestamp.from(now))
        == 1;
  }

  private static String vmsOf(LeaseTarget target) {
    return "SELECT v.id FROM vms v WHERE v."
        + (target.kind() == LeaseTarget.Kind.VM ? "id" : "stack_id")
        + " = ?";
  }

  private static String column(LeaseTarget target) {
    return target.kind() == LeaseTarget.Kind.VM ? "vm_id" : "stack_id";
  }

  private static Lease toLease(ResultSet row, int index) throws SQLException {
    UUID vmId = row.getObject("vm_id", UUID.class);
    UUID tenantId = row.getObject("tenant_id", UUID.class);
    return new Lease(
        row.getObject("id", UUID.class),
        vmId != null
            ? LeaseTarget.vm(vmId, tenantId)
            : LeaseTarget.stack(row.getObject("stack_id", UUID.class), tenantId),
        row.getTimestamp("expires_at").toInstant(),
        row.getTimestamp("set_at").toInstant(),
        row.getObject("set_by", UUID.class),
        row.getInt("renewals"),
        row.getTimestamp("created_at").toInstant());
  }
}
