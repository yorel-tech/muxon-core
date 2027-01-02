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
package com.yorel.muxon.services.moves;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.ComplianceFix;
import com.yorel.muxon.api.model.MoveNode;
import com.yorel.muxon.api.model.MoveReadinessState;
import com.yorel.muxon.api.model.VmMoveCreateRequest;
import com.yorel.muxon.api.model.VmMoveInfo;
import com.yorel.muxon.api.model.VmMoveReadiness;
import com.yorel.muxon.api.model.VmMoveState;
import com.yorel.muxon.api.model.VmMoveTarget;
import com.yorel.muxon.api.model.VmMoveTargets;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.MoveRequest;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.NodeChoice;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.Refusal.Broken;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.services.AuditService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/** Moves VMs to other servers when an administrator asks for it. */
@Service
public class VmMoveService {

  private static final int LISTED = 500;

  /** No placeholder for values, only for the condition that follows. */
  private static final String LIST =
      "SELECT m.*, v.name AS vm_name, t.id AS tenant_id, t.name AS tenant_name,"
          + " f.name AS from_name, COALESCE(m.to_node_id, m.wanted_node_id) AS target_id,"
          + " n.name AS target_name, COALESCE(u.display_name, u.username, u.email,"
          + " m.outside_user) AS user_name,"
          + " j.progress_percentage, j.current_step FROM vm_moves m"
          + " JOIN vms v ON v.id = m.vm_id"
          + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
          + " JOIN tenants t ON t.id = g.tenant_id"
          + " LEFT JOIN nodes f ON f.id = m.from_node_id"
          + " LEFT JOIN nodes n ON n.id = COALESCE(m.to_node_id, m.wanted_node_id)"
          + " LEFT JOIN idp_users u ON u.id = m.requested_by"
          + " LEFT JOIN jobs j ON j.id = m.job_id AND m.state = 'RUNNING'"
          + " WHERE m.datacenter_id = ? AND m.state <> 'SUGGESTED'";

  private final DatacenterRepository datacenters;
  private final TenantDatacenterGrantRepository grants;
  private final NodeRepository nodes;
  private final VmRepository vms;
  private final JobRepository jobs;
  private final IdpUserRepository users;
  private final HypervisorMoveChecks hypervisor;
  private final PlacementStore store;
  private final VmPlacements placements;
  private final VmMoves moves;
  private final VmMoveJobs moveJobs;
  private final AuditService audit;
  private final JdbcTemplate db;

  VmMoveService(
      DatacenterRepository datacenters,
      TenantDatacenterGrantRepository grants,
      NodeRepository nodes,
      VmRepository vms,
      JobRepository jobs,
      IdpUserRepository users,
      HypervisorMoveChecks hypervisor,
      PlacementStore store,
      VmPlacements placements,
      VmMoves moves,
      VmMoveJobs moveJobs,
      AuditService audit,
      JdbcTemplate db) {
    this.datacenters = datacenters;
    this.grants = grants;
    this.nodes = nodes;
    this.vms = vms;
    this.jobs = jobs;
    this.users = users;
    this.hypervisor = hypervisor;
    this.store = store;
    this.placements = placements;
    this.moves = moves;
    this.moveJobs = moveJobs;
    this.audit = audit;
    this.db = db;
  }

  // ── What can move ─────────────────────────────────────────────────────────

  /**
   * @param running whether the VM moves while it runs
   */
  record Readiness(MoveReadinessState state, List<String> reasons, boolean running) {}

  /** Every other server of the datacenter for a VM. */
  public VmMoveTargets targets(UUID datacenterId, UUID vmId) {
    VmEntity vm = requireVm(datacenterId, vmId);
    requireMovableStatus(vm);
    List<NodeEntity> cluster = nodes.findByGrantId(vm.getTenantDatacenterGrantId());
    VmMoveCheck check = hypervisor.ask(datacenterId, List.of(vm), cluster).get(vmId);
    Readiness readiness = readiness(vm, check);
    ClusterState state = load(vm, cluster);
    MoveRequest request = request(vm, readiness, check);
    return new VmMoveTargets()
        .state(readiness.state())
        .reasons(readiness.reasons())
        .localDiskBytes(check.localDiskBytes())
        .currentNode(
            cluster.stream()
                .filter(node -> node.getId().equals(vm.getNodeId()))
                .map(node -> new MoveNode().id(node.getId()).name(node.getName()))
                .findFirst()
                .orElse(null))
        .recommendedNodeId(best(state, request))
        .targets(
            NodeChoice.targets(state, request).stream()
                .map(
                    target ->
                        new VmMoveTarget()
                            .node(new MoveNode().id(target.node().id()).name(target.node().name()))
                            .reasons(target.against().stream().map(Broken::detail).toList())
                            .brokenPreferences(
                                target.preferences().stream().map(Broken::detail).toList()))
                .toList());
  }

  private static UUID best(ClusterState cluster, MoveRequest request) {
    try {
      return NodeChoice.chooseForMove(cluster, request, null, true).nodeId();
    } catch (NoNodeFitsException e) {
      return null;
    }
  }

  /** What each VM of a server needs so that it can move. */
  public List<VmMoveReadiness> movable(UUID datacenterId, UUID nodeId) {
    List<NodeEntity> cluster = clusterOf(datacenterId);
    if (cluster.stream().noneMatch(node -> node.getId().equals(nodeId))) {
      throw new EntityNotFoundException("Server not found: " + nodeId);
    }
    Set<UUID> ours =
        grants.findByDatacenter_Id(datacenterId).stream()
            .map(TenantDatacenterGrantEntity::getId)
            .collect(Collectors.toSet());
    List<VmEntity> found =
        vms.findByNodeId(nodeId, Pageable.unpaged()).stream()
            .filter(vm -> ours.contains(vm.getTenantDatacenterGrantId()))
            .filter(vm -> vm.getStatus() != VmStatus.DELETED && vm.getExternalId() != null)
            .sorted(java.util.Comparator.comparing(VmEntity::getName))
            .toList();
    Map<UUID, VmMoveCheck> checks =
        hypervisor.ask(
            datacenterId,
            found.stream().filter(vm -> obstacleOfStatus(vm) == null).toList(),
            cluster);
    List<VmMoveReadiness> result = new ArrayList<>();
    for (VmEntity vm : found) {
      Readiness readiness = withServers(vm, cluster, checks.get(vm.getId()));
      result.add(
          new VmMoveReadiness()
              .vmId(vm.getId())
              .vmName(vm.getName())
              .state(readiness.state())
              .reasons(readiness.reasons()));
    }
    return result;
  }

  private Readiness withServers(VmEntity vm, List<NodeEntity> cluster, VmMoveCheck check) {
    if (check == null) {
      return never(obstacleOfStatus(vm));
    }
    if (moveJobs.isMoving(vm.getId())) {
      return never("It is being moved.");
    }
    Readiness readiness = readiness(vm, check);
    if (readiness.state() == MoveReadinessState.NEVER) {
      return readiness;
    }
    try {
      NodeChoice.chooseForMove(load(vm, cluster), request(vm, readiness, check), null, true);
      return readiness;
    } catch (NoNodeFitsException e) {
      return never(e.refusal().textForTenant());
    }
  }

  /**
   * A VM that should be on another server.
   *
   * @param homeId the server where it should be, or null when Muxon may choose
   * @param brokenPreferences how many rules it breaks that hold when possible, or null when it
   *     breaks others
   */
  public record WantedMove(UUID vmId, UUID homeId, Integer brokenPreferences) {}

  /** What a move would do for VMs that should be elsewhere, by VM. */
  public Map<UUID, ComplianceFix> plan(UUID datacenterId, List<WantedMove> wanted) {
    Map<UUID, VmEntity> found =
        vms.findAllById(wanted.stream().map(WantedMove::vmId).toList()).stream()
            .collect(Collectors.toMap(VmEntity::getId, vm -> vm));
    List<NodeEntity> cluster = clusterOf(datacenterId);
    Map<UUID, VmMoveCheck> checks =
        hypervisor.ask(
            datacenterId,
            found.values().stream()
                .filter(vm -> obstacleOfStatus(vm) == null && vm.getExternalId() != null)
                .toList(),
            cluster);
    Map<UUID, ComplianceFix> plans = new HashMap<>();
    for (WantedMove move : wanted) {
      VmEntity vm = found.get(move.vmId());
      if (vm != null) {
        plans.put(move.vmId(), plan(vm, move, cluster, checks.get(move.vmId())));
      }
    }
    return plans;
  }

  private ComplianceFix plan(
      VmEntity vm, WantedMove move, List<NodeEntity> cluster, VmMoveCheck check) {
    if (check == null) {
      String obstacle = obstacleOfStatus(vm);
      return impossible(obstacle == null ? "The VM is not built yet." : obstacle);
    }
    if (moves.openOf(vm.getId()).isPresent()) {
      return impossible("It has a move already.");
    }
    Readiness readiness = readiness(vm, check);
    ComplianceFix fix =
        new ComplianceFix()
            .state(readiness.state())
            .reasons(readiness.reasons())
            .localDiskBytes(check.localDiskBytes());
    if (readiness.state() == MoveReadinessState.NEVER) {
      return fix;
    }
    ClusterState state = load(vm, cluster);
    MoveRequest request = request(vm, readiness, check);
    try {
      UUID target = NodeChoice.chooseForMove(state, request, move.homeId(), false).nodeId();
      NodeChoice.MoveTarget chosen =
          NodeChoice.targets(state, request).stream()
              .filter(one -> one.node().id().equals(target))
              .findFirst()
              .orElseThrow();
      if (move.brokenPreferences() != null
          && chosen.preferences().size() >= move.brokenPreferences()) {
        return impossible("No other server would meet more of its rules.");
      }
      return fix.targetNode(new MoveNode().id(target).name(chosen.node().name()));
    } catch (NoNodeFitsException e) {
      return impossible(e.refusal().textForAdministrator());
    }
  }

  private static ComplianceFix impossible(String reason) {
    return new ComplianceFix().state(MoveReadinessState.NEVER).reasons(List.of(reason));
  }

  private static Readiness never(String reason) {
    return new Readiness(MoveReadinessState.NEVER, List.of(reason), false);
  }

  private static String obstacleOfStatus(VmEntity vm) {
    return switch (vm.getStatus()) {
      case ACTIVE, STOPPED -> null;
      case SUSPENDED ->
          "The VM is suspended, and its memory is stored on its server. Resume or stop it first.";
      default -> "A VM with status " + vm.getStatus() + " cannot be moved.";
    };
  }

  private Readiness readiness(VmEntity vm, VmMoveCheck check) {
    Set<String> now = new LinkedHashSet<>(check.obstacles());
    if (check.running()) {
      String onlyStopped = onlyStopped(vm);
      if (onlyStopped != null) {
        now.add(onlyStopped);
      }
    }
    if (now.isEmpty()) {
      return new Readiness(MoveReadinessState.NOW, List.of(), check.running());
    }
    if (check.running() && check.obstaclesWhenStopped().isEmpty()) {
      return new Readiness(MoveReadinessState.WHEN_STOPPED, List.copyOf(now), false);
    }
    if (check.running()) {
      now.addAll(check.obstaclesWhenStopped());
    }
    return new Readiness(MoveReadinessState.NEVER, List.copyOf(now), check.running());
  }

  /** Why the VM must not be moved while it runs, or null if it may. */
  private String onlyStopped(VmEntity vm) {
    List<AttachedDevice> devices = store.devicesOf(vm.getId());
    if (!devices.isEmpty()) {
      return "The VM has a device of its server ("
          + devices.stream()
              .map(AttachedDevice::typeName)
              .distinct()
              .collect(Collectors.joining(", "))
          + "), so it cannot be moved while it runs.";
    }
    return vm.isMoveWhileRunning() ? null : "The VM is marked as not to be moved while it runs.";
  }

  private ClusterState load(VmEntity vm, List<NodeEntity> cluster) {
    return store.load(
        vm.getTenantDatacenterGrantId(),
        cluster.stream().map(NodeEntity::getId).toList(),
        List.of(vm.getId()));
  }

  private MoveRequest request(VmEntity vm, Readiness readiness, VmMoveCheck check) {
    return store
        .moveRequest(vm.getId(), readiness.running())
        .orElseThrow(() -> new EntityNotFoundException("VM not found: " + vm.getId()))
        .with(check.obstaclesByNode());
  }

  // ── Moving ────────────────────────────────────────────────────────────────

  /** Starts a move, or stores one that waits until the VM is stopped. */
  public VmMoveInfo move(UUID datacenterId, VmMoveCreateRequest wish) {
    VmEntity vm = requireVm(datacenterId, wish.getVmId());
    requireMovableStatus(vm);
    requireIdle(vm);
    List<NodeEntity> cluster = nodes.findByGrantId(vm.getTenantDatacenterGrantId());
    UUID wanted = wish.getTargetNodeId();
    if (wanted != null && cluster.stream().noneMatch(node -> node.getId().equals(wanted))) {
      throw new EntityNotFoundException("Server not found in this datacenter: " + wanted);
    }
    if (wanted != null && wanted.equals(vm.getNodeId())) {
      throw new IllegalStateException("The VM is on this server already.");
    }
    VmMoveCheck check = hypervisor.ask(datacenterId, List.of(vm), cluster).get(vm.getId());
    Readiness readiness = readiness(vm, check);
    boolean waits = check.running() && wish.getWhen() == VmMoveCreateRequest.WhenEnum.WHEN_STOPPED;
    if (readiness.state() == MoveReadinessState.NEVER
        || (readiness.state() == MoveReadinessState.WHEN_STOPPED && !waits)) {
      throw new IllegalStateException(
          String.join(" ", readiness.reasons())
              + (readiness.state() == MoveReadinessState.WHEN_STOPPED
                  ? " It can be moved when it is next stopped."
                  : ""));
    }
    UUID moveId;
    try {
      moveId =
          waits
              ? add(vm, datacenterId, wanted, true, check)
              : choose(vm, datacenterId, cluster, wanted, readiness, check);
    } catch (DuplicateKeyException e) {
      throw alreadyMoving();
    }
    audit(
        "vm:move",
        vm,
        datacenterId,
        Map.of("moveId", moveId.toString(), "whenStopped", String.valueOf(waits)));
    if (!waits) {
      try {
        moveJobs.dispatch(moveId, vm);
      } catch (RuntimeException e) {
        moves.end(moveId, VmMove.State.FAILED, "The move did not begin: " + e.getMessage());
        throw e;
      }
    }
    return require(datacenterId, moveId);
  }

  private UUID choose(
      VmEntity vm,
      UUID datacenterId,
      List<NodeEntity> cluster,
      UUID wanted,
      Readiness readiness,
      VmMoveCheck check) {
    List<UUID> groups =
        cluster.stream()
            .map(NodeEntity::getCluster)
            .filter(Objects::nonNull)
            .map(group -> group.getId())
            .distinct()
            .toList();
    return placements.choose(
        groups,
        () -> {
          PlacedVm place =
              NodeChoice.chooseForMove(
                  load(vm, cluster), request(vm, readiness, check), wanted, false);
          UUID id = add(vm, datacenterId, wanted, false, check);
          moves.reserve(id, place);
          return id;
        });
  }

  private UUID add(VmEntity vm, UUID datacenterId, UUID wanted, boolean waits, VmMoveCheck check) {
    IdpUserEntity user = currentUser();
    return moves.add(
        vm.getId(),
        datacenterId,
        vm.getNodeId(),
        wanted,
        VmMove.Cause.ADMIN,
        waits,
        check.localDiskBytes(),
        user == null ? null : user.getId());
  }

  public VmMoveInfo cancel(UUID datacenterId, UUID moveId) {
    VmMoveInfo move = require(datacenterId, moveId);
    if (!moves.cancel(moveId)) {
      throw new IllegalStateException("The move has ended already.");
    }
    vms.findById(move.getVmId())
        .ifPresent(
            vm -> audit("vm:move-cancel", vm, datacenterId, Map.of("moveId", moveId.toString())));
    return require(datacenterId, moveId);
  }

  private void requireIdle(VmEntity vm) {
    moves
        .openOf(vm.getId())
        .ifPresent(
            move -> {
              throw move.state() == VmMove.State.WAITING
                  ? new IllegalStateException(
                      "The VM has a move that waits until it is stopped. Cancel that one first.")
                  : alreadyMoving();
            });
    if (!jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
            List.of(vm.getId()), Set.of(JobStatus.PENDING, JobStatus.RUNNING))
        .isEmpty()) {
      throw new IllegalStateException("The VM is busy with another task. Try again when it ends.");
    }
  }

  private static IllegalStateException alreadyMoving() {
    return new IllegalStateException("The VM is being moved already.");
  }

  private static void requireMovableStatus(VmEntity vm) {
    String obstacle = obstacleOfStatus(vm);
    if (obstacle != null) {
      throw new IllegalStateException(obstacle);
    }
  }

  private VmEntity requireVm(UUID datacenterId, UUID vmId) {
    return vms.findById(vmId)
        .filter(vm -> vm.getStatus() != VmStatus.DELETED)
        .filter(
            vm ->
                grants
                    .findById(vm.getTenantDatacenterGrantId())
                    .filter(grant -> datacenterId.equals(grant.getDatacenter().getId()))
                    .isPresent())
        .orElseThrow(() -> new EntityNotFoundException("VM not found in this datacenter: " + vmId));
  }

  private List<NodeEntity> clusterOf(UUID datacenterId) {
    return nodes.findByCluster_IdIn(
        List.of(
            datacenters
                .findByIdWithNodeClusterAndProvider(datacenterId)
                .orElseThrow(
                    () -> new EntityNotFoundException("Datacenter not found: " + datacenterId))
                .getNodeCluster()
                .getId()));
  }

  private void audit(String action, VmEntity vm, UUID datacenterId, Map<String, String> more) {
    Map<String, String> data = new HashMap<>(more);
    data.put("name", vm.getName());
    data.put("datacenterId", datacenterId.toString());
    audit.logAction(
        action,
        currentUser(),
        grants
            .findById(vm.getTenantDatacenterGrantId())
            .map(TenantDatacenterGrantEntity::getTenant)
            .orElse(null),
        vm.getId(),
        data);
  }

  private IdpUserEntity currentUser() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof UserPrincipal caller
        ? users.findByExternalId(caller.id()).stream().findFirst().orElse(null)
        : null;
  }

  // ── Reading ───────────────────────────────────────────────────────────────

  /** Open moves first, then the others from new to old. */
  public List<VmMoveInfo> list(UUID datacenterId) {
    if (!datacenters.existsById(datacenterId)) {
      throw new EntityNotFoundException("Datacenter not found: " + datacenterId);
    }
    return db.query(
        LIST + " ORDER BY m.state NOT IN ('RUNNING', 'WAITING'), m.created_at DESC LIMIT " + LISTED,
        (row, i) -> info(row),
        datacenterId);
  }

  private VmMoveInfo require(UUID datacenterId, UUID moveId) {
    return db.query(LIST + " AND m.id = ?", (row, i) -> info(row), datacenterId, moveId).stream()
        .findFirst()
        .orElseThrow(() -> new EntityNotFoundException("Move not found: " + moveId));
  }

  private static VmMoveInfo info(ResultSet row) throws SQLException {
    boolean waits = "WAITING".equals(row.getString("state"));
    return new VmMoveInfo()
        .id(row.getObject("id", UUID.class))
        .vmId(row.getObject("vm_id", UUID.class))
        .vmName(row.getString("vm_name"))
        .tenantId(row.getObject("tenant_id", UUID.class))
        .tenantName(row.getString("tenant_name"))
        .fromNode(node(row, "from_node_id", "from_name"))
        .toNode(node(row, "target_id", "target_name"))
        .state(VmMoveState.fromValue(row.getString("state")))
        .whenStopped(row.getBoolean("when_stopped"))
        .cancelRequested(row.getBoolean("cancel_requested"))
        .localDiskBytes((Long) row.getObject("local_disk_bytes"))
        .progressPercentage((Integer) row.getObject("progress_percentage"))
        .currentStep(row.getString("current_step"))
        .error(row.getString("error"))
        .cause(VmMoveInfo.CauseEnum.fromValue(row.getString("cause")))
        .requestedBy(row.getString("user_name"))
        .jobId(row.getObject("job_id", UUID.class))
        .createdAt(time(row, "created_at"))
        // A waiting move keeps the time of an attempt that came to nothing.
        .startedAt(waits ? null : time(row, "started_at"))
        .endedAt(time(row, "ended_at"));
  }

  private static MoveNode node(ResultSet row, String id, String name) throws SQLException {
    UUID nodeId = row.getObject(id, UUID.class);
    return nodeId == null ? null : new MoveNode().id(nodeId).name(row.getString(name));
  }

  private static OffsetDateTime time(ResultSet row, String column) throws SQLException {
    Timestamp time = row.getTimestamp(column);
    return time == null ? null : time.toInstant().atOffset(ZoneOffset.UTC);
  }
}
