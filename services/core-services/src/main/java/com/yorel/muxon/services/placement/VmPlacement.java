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

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.VmPlacementGroup;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.GrantShare;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.NodeChoice;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.GroupView;
import com.yorel.muxon.db.placement.PlacementStore.NamedType;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.services.capacity.GuaranteeEdition;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * What new VMs ask of the node they go on. The API refuses a VM that no node can take, and the
 * worker decides again with the same rules when it builds the VM.
 */
@Component
public class VmPlacement {

  public static final int MAX_DEVICES = 16;

  /** Knows no node and no rule. */
  public static final VmPlacement NONE = new VmPlacement(null, null, null);

  /** Two servers could keep VMs apart, but not while one of them is down. */
  public static final int MIN_NODES_FOR_GROUPS = 3;

  private final ObjectProvider<PlacementPolicy> policy;
  private final PlacementStore store;
  private final AuthorizationService authorization;

  public VmPlacement(
      ObjectProvider<PlacementPolicy> policy,
      PlacementStore store,
      AuthorizationService authorization) {
    this.policy = policy;
    this.store = store;
    this.authorization = authorization;
  }

  private ObjectProvider<GuaranteeEdition> guarantees;

  @Autowired
  void setGuarantees(ObjectProvider<GuaranteeEdition> guarantees) {
    this.guarantees = guarantees;
  }

  /**
   * @throws ResponseStatusException with 422 if this edition has no CPU types and devices
   */
  public void requireEdition() {
    if (policy == null || policy.getIfAvailable() == null) {
      throw unprocessable("CPU types and devices need the Enterprise edition");
    }
  }

  /** Who is calling, or null when Muxon acts on its own. */
  static UserPrincipal caller() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null && authentication.getPrincipal() instanceof UserPrincipal user
        ? user
        : null;
  }

  /** Throws if the caller may not see the placement groups of the tenant. */
  public void requireGroupAccess(UUID tenantId) {
    UserPrincipal user = caller();
    if (user == null
        || !authorization.isAllowedForTenant(
            user, Permission.Actions.PLACEMENT_GROUP_READ, tenantId.toString())) {
      throw new PermissionDeniedException(Permission.Actions.PLACEMENT_GROUP_READ + " required");
    }
  }

  /**
   * Nodes that are down count as well, or an outage would block changes.
   *
   * @throws TooFewNodesForGroupsException if the datacenter of the grant is too small for groups
   */
  public void requireNodesForGroups(UUID grantId) {
    if (store.nodesOf(grantId).size() < MIN_NODES_FOR_GROUPS) {
      throw new TooFewNodesForGroupsException();
    }
  }

  /**
   * Checks what a new VM names and puts it on the VM, which is not saved yet.
   *
   * @param groupId its placement group, or null
   */
  public void prepare(
      UUID tenantId, UUID grantId, UUID datacenterId, UUID groupId, VmSpec spec, VmEntity vm) {
    if (groupId != null) {
      requireGroupAccess(tenantId);
      if (!store.isGroupOf(groupId, grantId)) {
        throw new EntityNotFoundException("Placement group not found: " + groupId);
      }
      vm.setPlacementGroupId(groupId);
    }
    prepareCpuType(datacenterId, spec.getCompute(), vm);
    prepareDevices(datacenterId, spec);
    prepareGuarantee(spec.getCompute());
  }

  private void prepareGuarantee(ComputeSpec compute) {
    if (compute.getGuaranteedCpus() == null && compute.getGuaranteedMemoryMb() == null) {
      return;
    }
    if (guarantees == null || guarantees.getIfAvailable() == null) {
      throw unprocessable("Guaranteed CPUs and memory need the Enterprise edition");
    }
    requireWithinSize(compute);
  }

  /** Refuses to guarantee more than the size of a VM. */
  public static void requireWithinSize(ComputeSpec compute) {
    Double cpus = compute.getGuaranteedCpus();
    Long memoryMb = compute.getGuaranteedMemoryMb();
    if (cpus != null && (cpus < 0 || cpus > compute.getCpus())) {
      throw new IllegalArgumentException(
          "The guaranteed CPUs of a VM must be between 0 and its " + compute.getCpus() + " CPUs");
    }
    if (memoryMb != null && (memoryMb < 0 || memoryMb > compute.getMemorySizeMb())) {
      throw new IllegalArgumentException(
          "The guaranteed memory of a VM must be between 0 and its "
              + compute.getMemorySizeMb()
              + " MB");
    }
  }

  private void prepareCpuType(UUID datacenterId, ComputeSpec compute, VmEntity vm) {
    boolean nested = Boolean.TRUE.equals(compute.getNestedVirtualization());
    String name = compute.getCpuType();
    if (name != null && !name.isBlank()) {
      requireEdition();
      if (nested) {
        throw new IllegalArgumentException(
            "A VM with nested virtualization has the CPU of its server, so it cannot have a CPU"
                + " type");
      }
      NamedType type =
          store
              .cpuType(datacenterId, name)
              .orElseThrow(
                  () ->
                      unprocessable("The datacenter does not offer the CPU type \"" + name + "\""));
      vm.setCpuTypeId(type.id());
      return;
    }
    compute.setCpuType(null);
    if (!nested && store != null) {
      store
          .defaultCpuType(datacenterId)
          .ifPresent(
              type -> {
                compute.setCpuType(type.name());
                vm.setCpuTypeId(type.id());
              });
    }
  }

  private void prepareDevices(UUID datacenterId, VmSpec spec) {
    Map<String, Integer> wanted = devices(spec);
    if (wanted.isEmpty()) {
      spec.setDevices(null);
      return;
    }
    requireEdition();
    if (wanted.values().stream().mapToInt(Integer::intValue).sum() > MAX_DEVICES) {
      throw new IllegalArgumentException("A VM can have at most " + MAX_DEVICES + " devices");
    }
    Map<String, UUID> offered = store.deviceTypes(datacenterId);
    wanted
        .keySet()
        .forEach(
            name -> {
              if (!offered.containsKey(name)) {
                throw unprocessable(
                    "The datacenter does not offer devices of the type \"" + name + "\"");
              }
            });
    // One entry for each type, as the limits and the other readers of the spec expect.
    spec.setDevices(
        wanted.entrySet().stream()
            .map(entry -> new DeviceRequest().type(entry.getKey()).count(entry.getValue()))
            .toList());
  }

  /** How many devices of each type a spec asks for. */
  public static Map<String, Integer> devices(VmSpec spec) {
    Map<String, Integer> wanted = new LinkedHashMap<>();
    if (spec != null && spec.getDevices() != null) {
      for (DeviceRequest device : spec.getDevices()) {
        wanted.merge(
            device.getType(), device.getCount() == null ? 1 : device.getCount(), Integer::sum);
      }
    }
    return wanted;
  }

  /** Gives a VM that was just saved its devices. Which ones they are is decided with its node. */
  public void created(UUID datacenterId, UUID vmId, VmSpec spec) {
    Map<String, Integer> wanted = devices(spec);
    if (wanted.isEmpty() || store == null) {
      return;
    }
    Map<String, UUID> offered = store.deviceTypes(datacenterId);
    List<UUID> slots = new ArrayList<>();
    wanted.forEach((name, count) -> slots.addAll(Collections.nCopies(count, offered.get(name))));
    store.addDevices(vmId, slots);
  }

  /**
   * Checks that new VMs, which are saved but not built, can all get a node. Nothing is held for
   * them, so another VM can still take the last place.
   *
   * @param asksForOs whether the caller can say what the operating system is
   * @throws com.yorel.muxon.db.placement.NoNodeFitsException if one of them cannot
   */
  public void check(UUID grantId, Collection<UUID> vmIds, boolean asksForOs) {
    List<UUID> nodes = store == null ? List.of() : store.nodesOf(grantId);
    if (nodes.isEmpty() || vmIds.isEmpty()) {
      return;
    }
    ClusterState cluster = store.load(grantId, nodes, vmIds);
    List<PlacementRequest> vms = store.requests(vmIds);
    if (asksForOs && cluster.policies().stream().anyMatch(rule -> !rule.osTypes().isEmpty())) {
      vms.stream()
          .filter(vm -> vm.traits().os() == null)
          .findFirst()
          .ifPresent(
              vm -> {
                throw unprocessable(
                    "Set spec.os.type of the VM \""
                        + vm.name()
                        + "\". In this datacenter, the operating system decides where a VM runs.");
              });
    }
    NodeChoice.check(cluster, vms);
  }

  /**
   * Checks that the server of a VM has room for another size of it. The caller must hold the lock
   * of the grant and record the size in the same transaction, so that no other VM gets the room.
   *
   * @param before the JSON of the spec that the VM has
   * @throws com.yorel.muxon.db.placement.NoNodeFitsException if the server has no room for what
   *     grows
   */
  public void checkSize(VmEntity vm, String before, String after) {
    UUID grantId = vm.getTenantDatacenterGrantId();
    // A VM on an unknown server cannot be checked, and was not before either.
    if (store == null || vm.getNodeId() == null) {
      return;
    }
    store.lockCapacityOfGrant(grantId);
    ClusterState cluster = store.load(grantId, store.nodesOf(grantId), List.of(vm.getId()));
    GrantShare share = store.share(grantId).orElse(GrantShare.NONE);
    store.requests(List.of(vm.getId())).stream()
        .findFirst()
        .ifPresent(
            stored ->
                NodeChoice.checkGrowth(
                    cluster,
                    vm.getNodeId(),
                    PlacementStore.withSpec(stored, share, before),
                    PlacementStore.withSpec(stored, share, after)));
  }

  /** Creates a group that belongs to a stack. */
  public UUID createGroup(
      UUID tenantId, UUID grantId, UUID stackId, String name, GroupRule.Kind kind, boolean must) {
    requireGroupAccess(tenantId);
    requireNodesForGroups(grantId);
    if (store.hasGroupNamed(grantId, name)) {
      throw new IllegalStateException("The datacenter already has a placement group named " + name);
    }
    return store.createGroup(
        grantId, stackId, name, kind, must ? Strength.REQUIRED : Strength.PREFERRED);
  }

  /** The placement groups of VMs, by VM. A VM without one is not in the map. */
  public Map<UUID, VmPlacementGroup> groupsOf(Collection<UUID> vmIds) {
    if (store == null || vmIds.isEmpty()) {
      return Map.of();
    }
    Map<UUID, UUID> groupIds = store.groupIdsOf(vmIds);
    Map<UUID, VmPlacementGroup> groups =
        store.groups(groupIds.values()).stream()
            .map(VmPlacement::toApi)
            .collect(Collectors.toMap(VmPlacementGroup::getId, Function.identity()));
    Map<UUID, VmPlacementGroup> byVm = new HashMap<>();
    groupIds.forEach((vm, group) -> byVm.put(vm, groups.get(group)));
    return byVm;
  }

  private static VmPlacementGroup toApi(GroupView group) {
    return new VmPlacementGroup()
        .id(group.rule().id())
        .name(group.rule().name())
        .rule(VmPlacementGroup.RuleEnum.fromValue(group.rule().kind().name()))
        .strength(VmPlacementGroup.StrengthEnum.fromValue(group.rule().strength().name()))
        .state(VmPlacementGroup.StateEnum.fromValue(group.state().name()));
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }
}
