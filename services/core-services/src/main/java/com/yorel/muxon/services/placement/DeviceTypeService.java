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

import com.yorel.muxon.api.model.DatacenterHardware;
import com.yorel.muxon.api.model.DeviceKind;
import com.yorel.muxon.api.model.DeviceType;
import com.yorel.muxon.api.model.DeviceTypeNode;
import com.yorel.muxon.api.model.DeviceTypeRequest;
import com.yorel.muxon.api.model.HardwareDevice;
import com.yorel.muxon.api.model.HardwareNode;
import com.yorel.muxon.api.model.MissingDevice;
import com.yorel.muxon.api.model.NamedItem;
import com.yorel.muxon.api.model.TenantCpuType;
import com.yorel.muxon.api.model.TenantDeviceType;
import com.yorel.muxon.api.model.TenantHardware;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.CpuNeed;
import com.yorel.muxon.db.placement.NodeChoice;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PolicyRule;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.providers.UsbSource;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.services.TenantQuotaService;
import com.yorel.muxon.services.placement.DeviceTypeStore.TypeRow;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The devices that a datacenter offers: USB in every edition, PCI with Enterprise. */
@Service
@ConditionalOnMissingClass("com.yorel.muxon.ent.controllers.HardwareTypesController")
public class DeviceTypeService {

  /** A vendor and product, which both PCI and USB have. */
  private static final String LIBVIRT_ID = "[0-9a-f]{4}:[0-9a-f]{4}";

  private final DeviceTypeStore types;
  private final PlacementStore placements;
  private final VmPlacement edition;
  private final TenantDatacenterGrantRepository grants;
  private final TenantQuotaService quotas;
  private final AuditService audit;
  private final IdpUserRepository users;

  DeviceTypeService(
      DeviceTypeStore types,
      PlacementStore placements,
      VmPlacement edition,
      TenantDatacenterGrantRepository grants,
      TenantQuotaService quotas,
      AuditService audit,
      IdpUserRepository users) {
    this.types = types;
    this.placements = placements;
    this.edition = edition;
    this.grants = grants;
    this.quotas = quotas;
    this.audit = audit;
    this.users = users;
  }

  /** What the last reading of the nodes found. */
  @Transactional(readOnly = true)
  public DatacenterHardware hardware(UUID datacenterId) {
    List<NodeState> nodes = placements.capacityOf(datacenterId).nodes();
    Map<String, HardwareDevice> devices = new TreeMap<>();
    for (NodeState node : nodes) {
      for (NodeDevices found : devicesOf(node)) {
        HardwareDevice device =
            devices.computeIfAbsent(
                found.source(),
                source ->
                    new HardwareDevice()
                        .source(UsbSource.name(source))
                        .kind(kind(UsbSource.isUsb(source)))
                        .count(0));
        device.setCount(device.getCount() + found.addresses().size());
        if (device.getDescription() == null) {
          device.setDescription(found.description());
        }
      }
    }
    return new DatacenterHardware()
        .nodes(
            nodes.stream()
                .map(
                    node ->
                        new HardwareNode()
                            .id(node.id())
                            .name(node.name())
                            .cpuVendor(node.cpuVendor())
                            .cpuFlags(node.cpuFlags()))
                .toList())
        .cpuModels(types.cpuModels(datacenterId))
        .devices(List.copyOf(devices.values()));
  }

  private static List<NodeDevices> devicesOf(NodeState node) {
    return node.devices() == null ? List.of() : node.devices();
  }

  private static Optional<NodeDevices> devicesOf(NodeState node, String source) {
    return devicesOf(node).stream().filter(found -> found.source().equals(source)).findFirst();
  }

  private static DeviceKind kind(boolean usb) {
    return usb ? DeviceKind.USB : DeviceKind.PCI;
  }

  @Transactional(readOnly = true)
  public List<DeviceType> list(UUID datacenterId) {
    List<TypeRow> rows = types.list(datacenterId);
    if (rows.isEmpty()) {
      return List.of();
    }
    ClusterState cluster = placements.capacityOf(datacenterId);
    Map<UUID, Integer> vms = types.vmsByType(datacenterId);
    Map<UUID, String> names =
        types.vmNames(
            cluster.vms().stream()
                .filter(vm -> !vm.devices().isEmpty())
                .map(PlacedVm::id)
                .toList());
    return rows.stream()
        .map(
            type ->
                new DeviceType()
                    .id(type.id())
                    .name(type.name())
                    .description(type.description())
                    .kind(kind(type.usb()))
                    .source(UsbSource.name(type.sources().getFirst()))
                    .sources(type.sources().stream().map(UsbSource::name).toList())
                    .nodes(
                        cluster.nodes().stream()
                            .flatMap(node -> use(type, node, cluster).stream())
                            .toList())
                    .vms(vms.getOrDefault(type.id(), 0))
                    .missing(
                        cluster.nodes().stream()
                            .flatMap(node -> missing(type, node, cluster, names))
                            .toList()))
        .toList();
  }

  private static Optional<DeviceTypeNode> use(TypeRow type, NodeState node, ClusterState cluster) {
    List<HeldDevice> held = heldOn(node, cluster).flatMap(vm -> vm.devices().stream()).toList();
    int total = 0;
    int free = 0;
    for (String source : type.sources()) {
      total += devicesOf(node, source).map(found -> found.addresses().size()).orElse(0);
      free +=
          NodeChoice.free(
              node,
              source,
              held.stream().filter(device -> source.equals(device.source())).toList());
    }
    return total == 0
        ? Optional.empty()
        : Optional.of(
            new DeviceTypeNode().id(node.id()).name(node.name()).total(total).used(total - free));
  }

  private static Stream<PlacedVm> heldOn(NodeState node, ClusterState cluster) {
    return cluster.vms().stream().filter(vm -> node.id().equals(vm.nodeId()));
  }

  /** The devices that VMs have and that are not plugged in, and mappings without their device. */
  private static Stream<MissingDevice> missing(
      TypeRow type, NodeState node, ClusterState cluster, Map<UUID, String> names) {
    if (!type.usb()) {
      return Stream.empty();
    }
    List<MissingDevice> missing = new ArrayList<>();
    heldOn(node, cluster)
        .forEach(
            vm ->
                vm.devices().stream()
                    .filter(device -> type.id().equals(device.typeId()))
                    .filter(device -> NodeChoice.isMissing(node, device))
                    .forEach(
                        device ->
                            missing.add(
                                missing(node, device.source())
                                    .vm(new NamedItem().id(vm.id()).name(names.get(vm.id()))))));
    Set<String> withVm = missing.stream().map(MissingDevice::getSource).collect(Collectors.toSet());
    type.sources().stream()
        .filter(source -> !withVm.contains(UsbSource.name(source)))
        .filter(
            source ->
                devicesOf(node, source).filter(found -> found.addresses().isEmpty()).isPresent())
        .forEach(source -> missing.add(missing(node, source)));
    return missing.stream();
  }

  private static MissingDevice missing(NodeState node, String source) {
    return new MissingDevice()
        .node(new NamedItem().id(node.id()).name(node.name()))
        .source(UsbSource.name(source));
  }

  private DeviceType require(UUID datacenterId, UUID id) {
    return list(datacenterId).stream()
        .filter(type -> type.getId().equals(id))
        .findFirst()
        .orElseThrow(DeviceTypeService::notFound);
  }

  private static EntityNotFoundException notFound() {
    return new EntityNotFoundException("Device type not found");
  }

  @Transactional
  public DeviceType create(UUID datacenterId, DeviceTypeRequest request) {
    lock(datacenterId);
    boolean usb = request.getKind() == DeviceKind.USB;
    if (!usb) {
      edition.requirePciTypeChange();
    }
    List<TypeRow> others = types.list(datacenterId);
    if (others.stream().anyMatch(other -> other.name().equalsIgnoreCase(request.getName()))) {
      throw new IllegalStateException("There is a device type with this name already");
    }
    List<String> sources = sources(request, usb);
    requireFree(sources, others);
    requireFormat(datacenterId, sources, usb);
    UUID id = UUID.randomUUID();
    types.insert(
        new TypeRow(id, datacenterId, request.getName(), request.getDescription(), usb, sources));
    audit("create", id, request);
    return require(datacenterId, id);
  }

  @Transactional
  public DeviceType update(UUID datacenterId, UUID id, DeviceTypeRequest request) {
    lock(datacenterId);
    TypeRow before = types.find(datacenterId, id).orElseThrow(DeviceTypeService::notFound);
    if (!before.usb()) {
      edition.requirePciTypeChange();
    }
    if (!before.name().equals(request.getName())) {
      throw new IllegalArgumentException(
          "The name cannot change, because profiles, blueprints and limits use it");
    }
    if (request.getKind() != null && request.getKind() != kind(before.usb())) {
      throw new IllegalArgumentException("The kind of a device type cannot change");
    }
    List<String> sources = sources(request, before.usb());
    if (!Set.copyOf(before.sources()).equals(Set.copyOf(sources))) {
      // No VM may get a device of the old mappings in the meantime.
      placements.lockCapacity(datacenterId);
      requireUnused(datacenterId, before, sources);
      requireFree(
          sources,
          types.list(datacenterId).stream().filter(other -> !other.id().equals(id)).toList());
      requireFormat(datacenterId, sources, before.usb());
    }
    types.update(
        new TypeRow(
            id, datacenterId, before.name(), request.getDescription(), before.usb(), sources));
    audit("update", id, request);
    return require(datacenterId, id);
  }

  @Transactional
  public void delete(UUID datacenterId, UUID id) {
    lock(datacenterId);
    TypeRow type = types.find(datacenterId, id).orElseThrow(DeviceTypeService::notFound);
    if (!type.usb() && edition.hasEdition()) {
      edition.requirePciTypeChange();
    }
    int vms = types.vmsByType(datacenterId).getOrDefault(id, 0);
    if (vms > 0) {
      throw new IllegalStateException(vmsHave(vms) + " a device of this type");
    }
    placements.policiesOf(datacenterId).stream()
        .filter(policy -> policy.deviceTypeIds().contains(id))
        .findFirst()
        .map(PolicyRule::name)
        .ifPresent(
            policy -> {
              throw new IllegalStateException(
                  "Placement policy " + policy + " uses this device type");
            });
    types.delete(id);
    audit("delete", id, Map.of("name", type.name()));
  }

  private void lock(UUID datacenterId) {
    if (!types.lockDatacenter(datacenterId)) {
      throw new EntityNotFoundException("Datacenter not found");
    }
  }

  private void audit(String what, UUID id, Object data) {
    UserPrincipal caller = VmPlacement.caller();
    audit.logAction(
        "device_type:" + what,
        caller == null
            ? null
            : users.findByExternalId(caller.id()).stream().findFirst().orElse(null),
        null,
        id,
        data);
  }

  private static String vmsHave(int vms) {
    return vms == 1 ? "1 VM has" : vms + " VMs have";
  }

  private static List<String> sources(DeviceTypeRequest request, boolean usb) {
    List<String> named =
        request.getSources() == null || request.getSources().isEmpty()
            ? Stream.ofNullable(request.getSource()).toList()
            : request.getSources();
    List<String> sources =
        named.stream()
            .map(String::strip)
            .filter(name -> !name.isEmpty())
            .distinct()
            .map(name -> usb ? UsbSource.of(name) : name)
            .toList();
    if (sources.isEmpty()) {
      throw new IllegalArgumentException("Say what the device type stands for");
    }
    return sources;
  }

  /** A type that VMs have keeps what it stands for, and USB may lose what no VM has. */
  private void requireUnused(UUID datacenterId, TypeRow before, List<String> sources) {
    if (!before.usb()) {
      int vms = types.vmsByType(datacenterId).getOrDefault(before.id(), 0);
      if (vms > 0) {
        throw new IllegalStateException(
            vmsHave(vms) + " such a device, so what the type stands for cannot change");
      }
      return;
    }
    placements.capacityOf(datacenterId).vms().stream()
        .map(PlacedVm::devices)
        .flatMap(Collection::stream)
        .filter(device -> before.id().equals(device.typeId()))
        .filter(device -> !sources.contains(device.source()))
        .findFirst()
        .ifPresent(
            device -> {
              throw new IllegalStateException(
                  "A VM has the device " + UsbSource.name(device.source()) + ", so it has to stay");
            });
  }

  private static void requireFree(List<String> sources, List<TypeRow> others) {
    for (TypeRow other : others) {
      if (other.sources().stream().anyMatch(sources::contains)) {
        throw new IllegalStateException(
            "The device type \"" + other.name() + "\" stands for these devices already");
      }
    }
  }

  private void requireFormat(UUID datacenterId, List<String> sources, boolean usb) {
    boolean libvirt = placements.isLibvirt(datacenterId);
    if (sources.size() > 1 && (libvirt || !usb)) {
      throw new IllegalArgumentException("Such a device type stands for one thing only");
    }
    for (String source : sources) {
      if (libvirt != UsbSource.name(source).matches(LIBVIRT_ID)) {
        String kind = usb ? "USB" : "PCI";
        throw new IllegalArgumentException(
            libvirt
                ? "Give the "
                    + kind
                    + " vendor and product, such as "
                    + (usb ? "0529:0001" : "10de:26b9")
                : "Give the name of a " + kind + " resource mapping of the Proxmox cluster");
      }
    }
  }

  /** Without the servers, and without what the types stand for. */
  @Transactional(readOnly = true)
  public TenantHardware ofTenant(UUID tenantId, UUID datacenterId) {
    TenantDatacenterGrantEntity grant =
        grants
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(() -> new EntityNotFoundException("Datacenter not found"));
    Object limits = grant.getLimits() == null ? null : grant.getLimits().get("devices");
    Map<?, ?> allowed = limits instanceof Map<?, ?> map ? map : Map.of();
    Map<String, Integer> used = quotas.getUsage(grant.getId()).devicesByType();
    boolean pci = edition.hasEdition();
    return new TenantHardware()
        .cpuTypes(pci ? cpuTypes(datacenterId) : List.of())
        .deviceTypes(
            list(datacenterId).stream()
                .filter(type -> pci || type.getKind() == DeviceKind.USB)
                .map(
                    type ->
                        new TenantDeviceType()
                            .name(type.getName())
                            .description(type.getDescription())
                            .kind(type.getKind())
                            .limit(
                                allowed.get(type.getName()) instanceof Number limit
                                    ? limit.intValue()
                                    : 0)
                            .used(used.getOrDefault(type.getName(), 0))
                            .available(!type.getNodes().isEmpty()))
                .toList());
  }

  private List<TenantCpuType> cpuTypes(UUID datacenterId) {
    List<NodeState> nodes = placements.capacityOf(datacenterId).nodes();
    return types.cpuTypes(datacenterId).stream()
        .map(
            type -> {
              CpuNeed need = new CpuNeed(type.name(), type.model(), type.flags(), type.vendor());
              return new TenantCpuType()
                  .name(type.name())
                  .description(type.description())
                  .isDefault(type.isDefault())
                  .available(
                      nodes.stream()
                          .anyMatch(node -> need.fits(node.cpuVendor(), node.cpuFlags())));
            })
        .toList();
  }
}
