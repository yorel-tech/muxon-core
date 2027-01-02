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
package com.yorel.muxon.db.moves;

import com.yorel.muxon.db.moves.VmMove.Cause;
import com.yorel.muxon.db.moves.VmMove.State;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The moves of VMs, for the API and for the workers. */
public class VmMoves {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final NamedParameterJdbcOperations db;

  public VmMoves(NamedParameterJdbcOperations db) {
    this.db = db;
  }

  /**
   * Stores a move that waits, or one that runs from now on.
   *
   * @throws org.springframework.dao.DuplicateKeyException if the VM has an open move already
   */
  public UUID add(
      UUID vmId,
      UUID datacenterId,
      UUID fromNodeId,
      UUID wantedNodeId,
      Cause cause,
      boolean waits,
      Long localDiskBytes,
      UUID requestedBy) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vm_moves (id, vm_id, datacenter_id, from_node_id, wanted_node_id, cause,"
            + " state, when_stopped, local_disk_bytes, requested_by, started_at)"
            + " VALUES (:id, :vm, :datacenter, CAST(:from AS uuid), CAST(:wanted AS uuid), :cause,"
            + " :state, :waits, CAST(:bytes AS bigint), CAST(:user AS uuid),"
            + " CASE WHEN :waits THEN NULL ELSE now() END)",
        new MapSqlParameterSource("id", id)
            .addValue("vm", vmId)
            .addValue("datacenter", datacenterId)
            .addValue("from", text(fromNodeId))
            .addValue("wanted", text(wantedNodeId))
            .addValue("cause", cause.name())
            .addValue("state", (waits ? State.WAITING : State.RUNNING).name())
            .addValue("waits", waits)
            .addValue("bytes", localDiskBytes)
            .addValue("user", text(requestedBy)));
    return id;
  }

  /** Writes down a move that somebody made at the hypervisor. */
  public UUID addOutside(UUID vmId, UUID fromNodeId, UUID toNodeId) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vm_moves (id, vm_id, datacenter_id, from_node_id, to_node_id, cause, state,"
            + " started_at, ended_at)"
            + " SELECT :id, v.id, g.datacenter_id, :from, :to, 'OUTSIDE', 'DONE', now(), now()"
            + " FROM vms v JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " WHERE v.id = :vm",
        new MapSqlParameterSource("id", id)
            .addValue("vm", vmId)
            .addValue("from", fromNodeId)
            .addValue("to", toNodeId));
    return id;
  }

  /** Writes down who made a move at the hypervisor. */
  public void setOutsideUser(UUID id, String user) {
    db.update(
        "UPDATE vm_moves SET outside_user = :user WHERE id = :id",
        new MapSqlParameterSource("id", id).addValue("user", user));
  }

  private static String text(UUID id) {
    return id == null ? null : id.toString();
  }

  public Optional<VmMove> find(UUID id) {
    return query("id = :id", new MapSqlParameterSource("id", id)).stream().findFirst();
  }

  /** The waiting or running move of a VM. */
  public Optional<VmMove> openOf(UUID vmId) {
    return Optional.ofNullable(openOf(List.of(vmId)).get(vmId));
  }

  /** The waiting and running moves of VMs, by VM. */
  public Map<UUID, VmMove> openOf(Collection<UUID> vmIds) {
    Map<UUID, VmMove> moves = new HashMap<>();
    if (!vmIds.isEmpty()) {
      query(
              "vm_id IN (:vms) AND state IN ('WAITING', 'RUNNING')",
              new MapSqlParameterSource("vms", vmIds))
          .forEach(move -> moves.put(move.vmId(), move));
    }
    return moves;
  }

  /** The running move that a job carries out. */
  public Optional<VmMove> runningOfJob(UUID jobId) {
    return query("job_id = :job AND state = 'RUNNING'", new MapSqlParameterSource("job", jobId))
        .stream()
        .findFirst();
  }

  /** Holds a place for the VM on its new node, next to the one it has. */
  public void reserve(UUID id, PlacedVm place) {
    db.update(
        "UPDATE vm_moves SET to_node_id = :node, devices = CAST(:devices AS jsonb)"
            + " WHERE id = :id AND state = 'RUNNING'",
        new MapSqlParameterSource("id", id)
            .addValue("node", place.nodeId())
            .addValue("devices", JSON.writeValueAsString(place.devices())));
  }

  public void setJob(UUID id, UUID jobId) {
    db.update(
        "UPDATE vm_moves SET job_id = :job WHERE id = :id",
        new MapSqlParameterSource("id", id).addValue("job", jobId));
  }

  public void setFrom(UUID id, UUID nodeId) {
    db.update(
        "UPDATE vm_moves SET from_node_id = :node WHERE id = :id",
        new MapSqlParameterSource("id", id).addValue("node", nodeId));
  }

  /**
   * Starts the waiting move of a VM.
   *
   * @return its ID, or nothing when none waits or another copy was faster
   */
  public Optional<UUID> begin(UUID vmId) {
    return db
        .queryForList(
            "UPDATE vm_moves SET state = 'RUNNING', started_at = now()"
                + " WHERE vm_id = :vm AND state = 'WAITING' RETURNING id",
            new MapSqlParameterSource("vm", vmId),
            UUID.class)
        .stream()
        .findFirst();
  }

  /**
   * Puts a move that has not begun on the hypervisor back to wait for the next stop. It keeps the
   * time of this attempt.
   */
  public void waitAgain(UUID id) {
    db.update(
        "UPDATE vm_moves SET state = 'WAITING', to_node_id = NULL,"
            + " devices = '[]', job_id = NULL WHERE id = :id AND state = 'RUNNING'",
        new MapSqlParameterSource("id", id));
  }

  /**
   * Ends a waiting move at once, and asks the worker to stop a running one.
   *
   * @return whether there was anything to cancel
   */
  public boolean cancel(UUID id) {
    return db.update(
            "UPDATE vm_moves SET cancel_requested = true,"
                + " ended_at = CASE WHEN state = 'WAITING' THEN now() END,"
                + " state = CASE WHEN state = 'WAITING' THEN 'CANCELLED' ELSE state END"
                + " WHERE id = :id AND state IN ('WAITING', 'RUNNING')",
            new MapSqlParameterSource("id", id))
        > 0;
  }

  public boolean isCancelRequested(UUID id) {
    return !db.queryForList(
            "SELECT 1 FROM vm_moves WHERE id = :id AND cancel_requested",
            new MapSqlParameterSource("id", id),
            Integer.class)
        .isEmpty();
  }

  /** Ends an open move. It no longer counts on its new node. */
  public boolean end(UUID id, State state, String error) {
    return db.update(
            "UPDATE vm_moves SET state = :state, error = :error, ended_at = now()"
                + " WHERE id = :id AND state IN ('WAITING', 'RUNNING')",
            new MapSqlParameterSource("id", id)
                .addValue("state", state.name())
                .addValue("error", error))
        > 0;
  }

  /**
   * The VMs of waiting moves that are stopped, because whoever should have started the move died.
   *
   * @param retrySeconds how long ago an attempt must be, if there was one
   */
  public List<UUID> vmsToMoveNow(long retrySeconds) {
    return db.queryForList(
        "SELECT m.vm_id FROM vm_moves m JOIN vms v ON v.id = m.vm_id"
            + " WHERE m.state = 'WAITING' AND v.status::text = 'STOPPED'"
            + " AND (m.started_at IS NULL OR m.started_at < :retry)",
        new MapSqlParameterSource(
            "retry", Timestamp.from(Instant.now().minusSeconds(retrySeconds))),
        UUID.class);
  }

  /**
   * Ends running moves without a job, or whose job is over, and moves of VMs that are gone.
   *
   * @param graceSeconds how long a move may be without a job, and how long its end may take to
   *     arrive
   */
  public int endAbandoned(long graceSeconds) {
    MapSqlParameterSource grace =
        new MapSqlParameterSource(
            "grace", Timestamp.from(Instant.now().minusSeconds(graceSeconds)));
    return db.update(
            "UPDATE vm_moves m SET state = 'FAILED', ended_at = now(),"
                + " error = COALESCE((SELECT j.error_message FROM jobs j WHERE j.id = m.job_id),"
                + " 'The move did not begin')"
                + " WHERE m.state = 'RUNNING' AND m.started_at < :grace AND NOT EXISTS ("
                + "   SELECT 1 FROM jobs j WHERE j.id = m.job_id"
                + "   AND (j.status::text IN ('PENDING', 'RUNNING') OR j.completed_at > :grace))",
            grace)
        + db.update(
            "UPDATE vm_moves m SET state = 'CANCELLED', ended_at = now()"
                + " FROM vms v WHERE v.id = m.vm_id AND m.state = 'WAITING'"
                + " AND v.status::text = 'DELETED'",
            new MapSqlParameterSource());
  }

  public int removeEndedBefore(Instant time) {
    return db.update(
        "DELETE FROM vm_moves WHERE ended_at < :time",
        new MapSqlParameterSource("time", Timestamp.from(time)));
  }

  private List<VmMove> query(String condition, MapSqlParameterSource parameters) {
    return db.query("SELECT * FROM vm_moves WHERE " + condition, parameters, (row, i) -> move(row));
  }

  private static VmMove move(ResultSet row) throws SQLException {
    return new VmMove(
        row.getObject("id", UUID.class),
        row.getObject("vm_id", UUID.class),
        row.getObject("datacenter_id", UUID.class),
        row.getObject("from_node_id", UUID.class),
        row.getObject("to_node_id", UUID.class),
        row.getObject("wanted_node_id", UUID.class),
        Cause.valueOf(row.getString("cause")),
        State.valueOf(row.getString("state")),
        row.getBoolean("when_stopped"),
        row.getBoolean("cancel_requested"),
        JSON.readValue(row.getString("devices"), new TypeReference<List<HeldDevice>>() {}),
        (Long) row.getObject("local_disk_bytes"),
        row.getString("reason"),
        row.getString("error"),
        row.getObject("requested_by", UUID.class),
        row.getObject("job_id", UUID.class),
        instant(row, "created_at"),
        instant(row, "started_at"),
        instant(row, "ended_at"));
  }

  private static Instant instant(ResultSet row, String column) throws SQLException {
    Timestamp time = row.getTimestamp(column);
    return time == null ? null : time.toInstant();
  }
}
