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
package com.yorel.muxon.db.claims;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The nodes chosen for VMs that are still being built. A VM's own row gets its node only some time
 * after the provider has built it.
 */
public class VmPlacements {

  /** Memory that a VM will take on a node. */
  public record Placement(UUID nodeId, long memoryMb) {}

  private final NamedParameterJdbcOperations db;
  private final TransactionOperations ownTransaction;

  public VmPlacements(NamedParameterJdbcOperations db, TransactionOperations ownTransaction) {
    this.db = db;
    this.ownTransaction = ownTransaction;
  }

  /**
   * Runs a choice in a transaction of its own, while no other copy chooses among nodes of the same
   * groups.
   */
  public <T> T choose(Collection<UUID> nodeGroups, Supplier<T> choice) {
    return ownTransaction.execute(
        tx -> {
          // In one order, so that two choices never wait for each other.
          nodeGroups.stream()
              .distinct()
              .sorted()
              .forEach(
                  group ->
                      db.query(
                          "SELECT pg_advisory_xact_lock(hashtextextended(:name, 0))",
                          new MapSqlParameterSource("name", "vm-placement:" + group),
                          row -> {}));
          return choice.get();
        });
  }

  /** Forgets the VMs whose node is stored by now, that failed or that are gone. */
  public void removeSettled() {
    db.update(
        "DELETE FROM vm_placements p USING vms v WHERE v.id = p.vm_id"
            + " AND (v.node_id IS NOT NULL OR v.status::text IN ('ERROR', 'DELETED'))",
        new MapSqlParameterSource());
  }

  /** The node chosen for this VM earlier, for example before its worker died. */
  public Optional<UUID> nodeOf(UUID vmId) {
    return db
        .queryForList(
            "SELECT node_id FROM vm_placements WHERE vm_id = :vm",
            new MapSqlParameterSource("vm", vmId),
            UUID.class)
        .stream()
        .findFirst();
  }

  /** What is being built on these nodes, without the given VM. */
  public List<Placement> on(Collection<UUID> nodeIds, UUID exceptVmId) {
    return db.query(
        "SELECT node_id, memory_mb FROM vm_placements"
            + " WHERE node_id IN (:nodes) AND vm_id <> :vm",
        new MapSqlParameterSource("nodes", nodeIds).addValue("vm", exceptVmId),
        (row, i) -> new Placement(row.getObject("node_id", UUID.class), row.getLong("memory_mb")));
  }

  public void save(UUID vmId, Placement placement) {
    db.update(
        "INSERT INTO vm_placements (vm_id, node_id, memory_mb) VALUES (:vm, :node, :memory)"
            + " ON CONFLICT (vm_id) DO UPDATE"
            + " SET node_id = excluded.node_id, memory_mb = excluded.memory_mb",
        new MapSqlParameterSource("vm", vmId)
            .addValue("node", placement.nodeId())
            .addValue("memory", placement.memoryMb()));
  }
}
