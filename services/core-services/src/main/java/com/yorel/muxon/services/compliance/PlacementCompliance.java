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

import com.yorel.muxon.api.model.BrokenRule;
import com.yorel.muxon.api.model.ComplianceFix;
import com.yorel.muxon.api.model.ComplianceFixResult;
import com.yorel.muxon.api.model.MoveNode;
import com.yorel.muxon.api.model.MoveReadinessState;
import com.yorel.muxon.api.model.NoncompliantVm;
import com.yorel.muxon.api.model.NoncompliantVm.CauseEnum;
import com.yorel.muxon.api.model.NoncompliantVm.StateEnum;
import com.yorel.muxon.api.model.NoncompliantVmList;
import com.yorel.muxon.api.model.VmMoveCreateRequest;
import com.yorel.muxon.api.model.VmMoveCreateRequest.WhenEnum;
import com.yorel.muxon.api.model.VmMoveInfo;
import com.yorel.muxon.api.model.VmMoveState;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.placement.Compliance;
import com.yorel.muxon.db.placement.Compliance.Break;
import com.yorel.muxon.db.placement.Compliance.Resident;
import com.yorel.muxon.db.placement.Compliance.RuleKind;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.SettledVm;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.services.compliance.BreakStore.Known;
import com.yorel.muxon.services.moves.VmMoveService;
import com.yorel.muxon.services.moves.VmMoveService.WantedMove;
import com.yorel.muxon.services.placement.PlacementPolicy;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** VMs that are not where the rules want them: which, why, and how to move them there. */
@Service
public class PlacementCompliance {

  private static final Logger log = LoggerFactory.getLogger(PlacementCompliance.class);

  /**
   * A rule that a VM breaks.
   *
   * @param known since when, and how it came about
   */
  record Finding(SettledVm vm, Break broken, Known known) {}

  private final DatacenterRepository datacenters;
  private final PlacementStore store;
  private final BreakStore breaks;
  private final VmMoveService moves;
  private final ObjectProvider<PlacementPolicy> edition;

  PlacementCompliance(
      DatacenterRepository datacenters,
      PlacementStore store,
      BreakStore breaks,
      VmMoveService moves,
      ObjectProvider<PlacementPolicy> edition) {
    this.datacenters = datacenters;
    this.store = store;
    this.breaks = breaks;
    this.moves = moves;
    this.edition = edition;
  }

  /** What is wrong in a datacenter now. Also writes down what is new, and forgets what is over. */
  List<Finding> check(UUID datacenterId) {
    Map<UUID, SettledVm> settled =
        store.settledVms(datacenterId).stream()
            .collect(Collectors.toMap(SettledVm::id, Function.identity()));
    Map<UUID, List<Break>> found = settled.isEmpty() ? Map.of() : broken(datacenterId, settled);
    Map<BreakStore.Key, Known> known = breaks.remember(datacenterId, found);
    return found.entrySet().stream()
        .flatMap(
            entry ->
                entry.getValue().stream()
                    .map(
                        broken ->
                            new Finding(
                                settled.get(entry.getKey()),
                                broken,
                                known.get(BreakStore.Key.of(entry.getKey(), broken)))))
        .filter(finding -> finding.known() != null)
        .sorted(Comparator.comparing(finding -> finding.vm().name()))
        .toList();
  }

  private Map<UUID, List<Break>> broken(UUID datacenterId, Map<UUID, SettledVm> settled) {
    Map<UUID, BreakStore.Mobility> mobility = breaks.mobility(datacenterId);
    List<Resident> residents =
        store.requests(settled.keySet()).stream()
            .map(
                request -> {
                  BreakStore.Mobility how =
                      mobility.getOrDefault(request.vmId(), BreakStore.Mobility.NONE);
                  return new Resident(
                      hasHardwareRules() ? request : withoutCpuType(request),
                      settled.get(request.vmId()).nodeId(),
                      how.stopped(),
                      how.movesWhileRunning(),
                      how.moving());
                })
            .toList();
    return Compliance.check(
        store.nodesOfDatacenter(datacenterId),
        residents,
        hasHardwareRules() ? store.policiesOf(datacenterId) : List.of());
  }

  /** Policies and CPU types belong to Enterprise. */
  private boolean hasHardwareRules() {
    return edition.getIfAvailable() != null;
  }

  private static PlacementRequest withoutCpuType(PlacementRequest request) {
    return new PlacementRequest(
        request.vmId(),
        request.name(),
        request.memoryMb(),
        request.cpus(),
        request.traits(),
        request.group(),
        null,
        request.devices(),
        request.storages(),
        request.grantId(),
        request.guarantee());
  }

  // ── For the API ───────────────────────────────────────────────────────────

  /** What the caller may know. */
  private Map<UUID, List<Finding>> visible(UUID datacenterId) {
    if (!datacenters.existsById(datacenterId)) {
      throw new EntityNotFoundException("Datacenter not found: " + datacenterId);
    }
    PlacementPolicy policies = edition.getIfAvailable();
    boolean all = policies != null && policies.maySeePolicies();
    return check(datacenterId).stream()
        .filter(finding -> all || finding.broken().kind() == RuleKind.GROUP)
        .collect(
            Collectors.groupingBy(
                finding -> finding.vm().id(), LinkedHashMap::new, Collectors.toList()));
  }

  /**
   * @param withFix whether to ask the hypervisor what a fix would do
   */
  public NoncompliantVmList list(UUID datacenterId, boolean withFix) {
    Map<UUID, List<Finding>> found = visible(datacenterId);
    NoncompliantVmList list = new NoncompliantVmList().items(new ArrayList<>());
    if (found.isEmpty()) {
      return list;
    }
    Map<UUID, VmMoveInfo> open = new HashMap<>();
    Map<UUID, VmMoveInfo> byId = new HashMap<>();
    for (VmMoveInfo move : moves.list(datacenterId)) {
      byId.put(move.getId(), move);
      if (move.getState() == VmMoveState.RUNNING || move.getState() == VmMoveState.WAITING) {
        open.put(move.getVmId(), move);
      }
    }
    Map<UUID, ComplianceFix> fixes = Map.of();
    if (withFix) {
      try {
        fixes =
            moves.plan(
                datacenterId,
                found.entrySet().stream()
                    .filter(entry -> !open.containsKey(entry.getKey()))
                    .map(entry -> wanted(entry.getKey(), entry.getValue()))
                    .toList());
      } catch (IllegalStateException e) {
        // The list is worth showing without the hypervisor.
        log.warn("Fixes in datacenter {} were not checked: {}", datacenterId, e.getMessage());
        list.setFixError(e.getMessage());
      }
    }
    for (List<Finding> findings : found.values()) {
      UUID vmId = findings.getFirst().vm().id();
      list.addItemsItem(toApi(findings, byId).openMove(open.get(vmId)).fix(fixes.get(vmId)));
    }
    return list;
  }

  private static NoncompliantVm toApi(List<Finding> findings, Map<UUID, VmMoveInfo> moves) {
    SettledVm vm = findings.getFirst().vm();
    Finding first =
        findings.stream()
            .min(
                Comparator.comparing((Finding finding) -> !finding.broken().required())
                    .thenComparing(finding -> finding.known().since()))
            .orElseThrow();
    return new NoncompliantVm()
        .vmId(vm.id())
        .vmName(vm.name())
        .tenantId(vm.tenantId())
        .tenantName(vm.tenantName())
        .node(new MoveNode().id(vm.nodeId()).name(vm.nodeName()))
        .state(first.broken().required() ? StateEnum.NOT_COMPLIANT : StateEnum.PREFERENCE_NOT_MET)
        .rules(findings.stream().map(finding -> toApi(finding.broken())).toList())
        .since(first.known().since().atOffset(ZoneOffset.UTC))
        .cause(CauseEnum.fromValue(first.known().cause().name()))
        .outsideMove(first.known().moveId() == null ? null : moves.get(first.known().moveId()));
  }

  private static BrokenRule toApi(Break broken) {
    return new BrokenRule()
        .kind(BrokenRule.KindEnum.fromValue(broken.kind().name()))
        .id(broken.kind() == RuleKind.CPU_TYPE ? null : broken.ruleId())
        .name(broken.name())
        .required(broken.required())
        .groupRule(
            broken.groupRule() == null
                ? null
                : BrokenRule.GroupRuleEnum.fromValue(broken.groupRule().name()));
  }

  private static WantedMove wanted(UUID vmId, List<Finding> findings) {
    List<Break> broken = findings.stream().map(Finding::broken).toList();
    return new WantedMove(
        vmId,
        broken.stream().map(Break::homeId).filter(Objects::nonNull).findFirst().orElse(null),
        broken.stream().anyMatch(Break::required) ? null : broken.size());
  }

  // ── Fixing ────────────────────────────────────────────────────────────────

  /** Starts a move for each of these VMs, or says why not. */
  public List<ComplianceFixResult> fix(UUID datacenterId, List<UUID> vmIds) {
    Map<UUID, List<Finding>> found = visible(datacenterId);
    List<UUID> wanted = new ArrayList<>(new LinkedHashSet<>(vmIds));
    Map<UUID, WantedMove> moving =
        wanted.stream()
            .filter(found::containsKey)
            .collect(Collectors.toMap(Function.identity(), id -> wanted(id, found.get(id))));
    Map<UUID, ComplianceFix> plans =
        moving.isEmpty() ? Map.of() : moves.plan(datacenterId, List.copyOf(moving.values()));
    return wanted.stream().map(id -> fix(datacenterId, id, moving.get(id), plans.get(id))).toList();
  }

  private ComplianceFixResult fix(
      UUID datacenterId, UUID vmId, WantedMove wanted, ComplianceFix plan) {
    ComplianceFixResult result = new ComplianceFixResult().vmId(vmId);
    if (wanted == null || plan == null) {
      return result.error("The VM does not break a rule in this datacenter.");
    }
    if (plan.getState() == MoveReadinessState.NEVER) {
      return result.error(String.join(" ", plan.getReasons()));
    }
    try {
      return result.move(
          moves.move(
              datacenterId,
              new VmMoveCreateRequest()
                  .vmId(vmId)
                  .targetNodeId(wanted.homeId())
                  .when(
                      plan.getState() == MoveReadinessState.WHEN_STOPPED
                          ? WhenEnum.WHEN_STOPPED
                          : WhenEnum.NOW)));
    } catch (NoNodeFitsException e) {
      return result.error(e.refusal().textForAdministrator());
    } catch (IllegalStateException | EntityNotFoundException e) {
      return result.error(e.getMessage());
    }
  }

  /** The datacenters where something can be wrong, or was. */
  List<UUID> datacentersToCheck() {
    return breaks.datacentersWithRules();
  }
}
