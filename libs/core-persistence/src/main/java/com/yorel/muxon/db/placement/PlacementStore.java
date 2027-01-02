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
package com.yorel.muxon.db.placement;

import com.yorel.muxon.db.claims.VmPlacements;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PolicyRule.Effect;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.UsbSource;
import com.yorel.muxon.providers.VmComputeSize;
import com.yorel.muxon.providers.VmTuning;
import com.yorel.muxon.providers.usage.NodeDevices;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads what {@link NodeChoice} needs, for the API and for the workers. */
public class PlacementStore {

  /** Where the drivers put the disks of a VM without a storage class. */
  public static final String PROXMOX_DISKS = "local-lvm";

  private static final String LIBVIRT_DISKS = "default";

  /** Where the Proxmox driver keeps images, ISOs and first-boot disks. */
  private static final String PROXMOX_IMAGES = "local";

  /** VMs that are on a node or will be. One that failed before it was built is not. */
  public static final String EXISTS =
      " v.status::text <> 'DELETED' AND NOT (v.status::text = 'ERROR' AND v.external_id IS NULL) ";

  /** The operating system of a VM: that of its template, or else the one it was created with. */
  private static final String OS =
      " lower(COALESCE(i.template_spec #>> '{metadata,osFamily}', v.spec #>> '{os,type}')) ";

  /** What {@link GrantShare} needs of a grant g. */
  private static final String SHARE =
      "g.guaranteed_cpu_percent, g.guaranteed_memory_percent,"
          + " (g.limits ->> 'maxCpus')::bigint AS max_cpus,"
          + " (g.limits ->> 'maxMemoryGb')::bigint * 1024 AS max_memory_mb";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final NamedParameterJdbcOperations db;
  private final Supplier<StorageOverrideRepository> overrides;

  public PlacementStore(
      NamedParameterJdbcOperations db, Supplier<StorageOverrideRepository> overrides) {
    this.db = db;
    this.overrides = overrides;
  }

  /** The nodes that the VMs of a grant can go on. */
  public List<UUID> nodesOf(UUID grantId) {
    return db.queryForList(
        "SELECT n.id FROM nodes n JOIN datacenters d ON d.node_cluster_id = n.cluster_id"
            + " JOIN tenant_datacenter_grants g ON g.datacenter_id = d.id WHERE g.id = :grant",
        new MapSqlParameterSource("grant", grantId),
        UUID.class);
  }

  /**
   * @param nodeIds not empty
   * @param except VMs to leave out, because they still need a node
   */
  public ClusterState load(UUID grantId, Collection<UUID> nodeIds, Collection<UUID> except) {
    MapSqlParameterSource grant = new MapSqlParameterSource("grant", grantId);
    String datacenter = "(SELECT datacenter_id FROM tenant_datacenter_grants WHERE id = :grant)";
    Set<String> sources =
        new LinkedHashSet<>(
            db.queryForList(
                "SELECT source FROM device_types WHERE kind = 'PCI' AND datacenter_id = "
                    + datacenter,
                grant,
                String.class));
    boolean libvirt =
        db.queryForList(
                "SELECT p.type::text FROM nodes n JOIN providers p ON p.id = n.provider_id"
                    + " WHERE n.id IN (:nodes)",
                new MapSqlParameterSource("nodes", nodeIds),
                String.class)
            .contains("LIBVIRT");
    List<PlacedVm> vms = new ArrayList<>(vmsOn(nodeIds, except));
    vms.addAll(arriving(nodeIds, except));
    return new ClusterState(
        nodes(nodeIds),
        vms,
        policies(datacenter, grant),
        sources,
        libvirt,
        rules(datacenter, grant));
  }

  /** The nodes of a datacenter. */
  public List<NodeState> nodesOfDatacenter(UUID datacenterId) {
    return nodes(
        db.queryForList(
            "SELECT n.id FROM nodes n JOIN datacenters d ON d.node_cluster_id = n.cluster_id"
                + " WHERE d.id = :datacenter",
            new MapSqlParameterSource("datacenter", datacenterId),
            UUID.class));
  }

  /** The servers and VMs of a datacenter, without the rules about where a VM may go. */
  public ClusterState capacityOf(UUID datacenterId) {
    MapSqlParameterSource datacenter = new MapSqlParameterSource("datacenter", datacenterId);
    List<UUID> nodeIds =
        db.queryForList(
            "SELECT n.id FROM nodes n JOIN datacenters d ON d.node_cluster_id = n.cluster_id"
                + " WHERE d.id = :datacenter",
            datacenter,
            UUID.class);
    return new ClusterState(
        nodes(nodeIds),
        nodeIds.isEmpty() ? List.of() : vmsOn(nodeIds, List.of()),
        List.of(),
        Set.of(),
        false,
        rules(":datacenter", datacenter));
  }

  /** Whether the hypervisor of a datacenter is libvirt. */
  public boolean isLibvirt(UUID datacenterId) {
    return db.queryForList(
            "SELECT p.type::text FROM datacenters d"
                + " JOIN node_clusters c ON c.id = d.node_cluster_id"
                + " JOIN providers p ON p.id = c.provider_id WHERE d.id = :id",
            new MapSqlParameterSource("id", datacenterId),
            String.class)
        .contains("LIBVIRT");
  }

  /** What counts for a VM with this compute part of its spec, as the JSON of the whole spec. */
  public static PlacementRequest withSpec(PlacementRequest vm, GrantShare share, String spec) {
    VmComputeSize size = VmComputeSize.fromSpec(spec);
    return vm.withSize(
        size.memoryMb(),
        size.cpus(),
        Guarantee.of(share, size.cpus(), size.memoryMb(), JSON.readTree(spec).path("compute")));
  }

  private CapacityRules rules(String datacenter, MapSqlParameterSource parameters) {
    List<GrantShare> shares =
        db.query(
            "SELECT g.id, "
                + SHARE
                + " FROM tenant_datacenter_grants g WHERE g.datacenter_id = "
                + datacenter,
            parameters,
            (row, i) -> share(row.getObject("id", UUID.class), row));
    return db
        .query(
            "SELECT memory_ratio, cpu_ratio, spare_nodes, host_memory_mb FROM datacenters"
                + " WHERE id = "
                + datacenter,
            parameters,
            (row, i) ->
                new CapacityRules(
                    number(row, "memory_ratio"),
                    number(row, "cpu_ratio"),
                    row.getInt("spare_nodes"),
                    row.getObject("host_memory_mb", Long.class),
                    shares))
        .stream()
        .findFirst()
        .orElse(CapacityRules.NONE);
  }

  private static Double number(ResultSet row, String column) throws SQLException {
    BigDecimal value = row.getBigDecimal(column);
    return value == null ? null : value.doubleValue();
  }

  private static GrantShare share(UUID grantId, ResultSet row) throws SQLException {
    return new GrantShare(
        grantId,
        row.getInt("guaranteed_cpu_percent"),
        row.getInt("guaranteed_memory_percent"),
        row.getObject("max_cpus", Long.class),
        row.getObject("max_memory_mb", Long.class));
  }

  /** The limits and guarantee of a tenant in a datacenter. */
  public Optional<GrantShare> share(UUID grantId) {
    return db
        .query(
            "SELECT g.id, " + SHARE + " FROM tenant_datacenter_grants g WHERE g.id = :grant",
            new MapSqlParameterSource("grant", grantId),
            (row, i) -> share(grantId, row))
        .stream()
        .findFirst();
  }

  /**
   * Waits until nobody else chooses a node in the datacenter of this grant or changes what it may
   * give out, and keeps others waiting until the transaction ends. Take the lock of a grant first.
   */
  public void lockCapacityOfGrant(UUID grantId) {
    lockCapacity(
        "SELECT d.node_cluster_id FROM datacenters d JOIN tenant_datacenter_grants g"
            + " ON g.datacenter_id = d.id WHERE g.id = :id",
        grantId);
  }

  /** Like {@link #lockCapacityOfGrant}, for a datacenter. */
  public void lockCapacity(UUID datacenterId) {
    lockCapacity("SELECT node_cluster_id FROM datacenters WHERE id = :id", datacenterId);
  }

  private void lockCapacity(String clusterQuery, UUID id) {
    db.queryForList(clusterQuery, new MapSqlParameterSource("id", id), UUID.class)
        .forEach(
            cluster ->
                db.query(
                    "SELECT pg_advisory_xact_lock(hashtextextended(:name, 0))",
                    new MapSqlParameterSource("name", VmPlacements.lockName(cluster)),
                    row -> {}));
  }

  public List<NodeState> nodes(Collection<UUID> nodeIds) {
    return nodeIds.isEmpty()
        ? List.of()
        : db.query(
            "SELECT * FROM nodes WHERE id IN (:nodes) ORDER BY name",
            new MapSqlParameterSource("nodes", nodeIds),
            (row, i) ->
                new NodeState(
                    row.getObject("id", UUID.class),
                    row.getString("name"),
                    "READY".equals(row.getString("status")),
                    row.getLong("mem_mb"),
                    row.getInt("cpu_total"),
                    row.getString("cpu_vendor"),
                    texts(row.getArray("cpu_flags")),
                    texts(row.getArray("storages")),
                    devices(row.getString("devices")),
                    row.getInt("other_guests"),
                    row.getInt("other_vcpus"),
                    row.getLong("other_memory_mb")));
  }

  private static List<NodeDevices> devices(String json) {
    return json == null ? null : JSON.readValue(json, new TypeReference<List<NodeDevices>>() {});
  }

  /** The VMs that are on these nodes, down or not, and those being built there. */
  private List<PlacedVm> vmsOn(Collection<UUID> nodeIds, Collection<UUID> except) {
    MapSqlParameterSource nodes = new MapSqlParameterSource("nodes", nodeIds);
    String from =
        " FROM vms v LEFT JOIN vm_placements p ON p.vm_id = v.id"
            + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " WHERE COALESCE(v.node_id, p.node_id) IN (:nodes) AND"
            + EXISTS;
    Map<UUID, List<HeldDevice>> devices = new HashMap<>();
    db.query(
        "SELECT h.vm_id, t.id, COALESCE(h.source, t.source) AS source, h.address FROM vm_devices h"
            + " JOIN device_types t ON t.id = h.device_type_id"
            + " WHERE h.vm_id IN (SELECT v.id"
            + from
            + ")",
        nodes,
        row -> {
          devices
              .computeIfAbsent(row.getObject("vm_id", UUID.class), id -> new ArrayList<>())
              .add(held(row));
        });
    return db
        .query(
            "SELECT v.id, COALESCE(v.node_id, p.node_id) AS node, v.placement_group_id,"
                // A VM that is being resized counts with the larger size.
                + " COALESCE(v.reserved_spec, v.spec) #>> '{compute}' AS size,"
                + " v.tenant_datacenter_grant_id AS grant_id, "
                + SHARE
                + from,
            nodes,
            (row, i) -> {
              UUID id = row.getObject("id", UUID.class);
              String compute = row.getString("size");
              VmComputeSize size = size(compute);
              UUID grantId = row.getObject("grant_id", UUID.class);
              return new PlacedVm(
                  id,
                  row.getObject("node", UUID.class),
                  size.memoryMb(),
                  size.cpus(),
                  row.getObject("placement_group_id", UUID.class),
                  devices.getOrDefault(id, List.of()),
                  grantId,
                  guarantee(share(grantId, row), size, compute));
            })
        .stream()
        .filter(vm -> !except.contains(vm.id()))
        .toList();
  }

  private static HeldDevice held(ResultSet row) throws SQLException {
    return new HeldDevice(
        row.getObject("id", UUID.class), row.getString("source"), row.getString("address"));
  }

  /** VMs that are on their way to these nodes, and so count there as well. */
  private List<PlacedVm> arriving(Collection<UUID> nodeIds, Collection<UUID> except) {
    return db
        .query(
            "SELECT v.id, m.to_node_id, m.devices::text AS devices, v.placement_group_id,"
                + " v.spec #>> '{compute}' AS size, g.id AS grant_id, "
                + SHARE
                + " FROM vm_moves m JOIN vms v ON v.id = m.vm_id"
                + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
                + " WHERE m.state = 'RUNNING' AND m.to_node_id IN (:nodes)"
                + " AND m.to_node_id IS DISTINCT FROM v.node_id",
            new MapSqlParameterSource("nodes", nodeIds),
            (row, i) -> {
              String compute = row.getString("size");
              VmComputeSize size = size(compute);
              UUID grantId = row.getObject("grant_id", UUID.class);
              return new PlacedVm(
                  row.getObject("id", UUID.class),
                  row.getObject("to_node_id", UUID.class),
                  size.memoryMb(),
                  size.cpus(),
                  row.getObject("placement_group_id", UUID.class),
                  JSON.readValue(
                      row.getString("devices"), new TypeReference<List<HeldDevice>>() {}),
                  grantId,
                  guarantee(share(grantId, row), size, compute));
            })
        .stream()
        .filter(vm -> !except.contains(vm.id()))
        .toList();
  }

  private static Guarantee guarantee(GrantShare share, VmComputeSize size, String compute) {
    return Guarantee.of(
        share, size.cpus(), size.memoryMb(), compute == null ? null : JSON.readTree(compute));
  }

  private static VmComputeSize size(String compute) {
    return VmComputeSize.fromSpec(compute == null ? null : "{\"compute\":" + compute + "}");
  }

  private List<PolicyRule> policies(String datacenter, MapSqlParameterSource parameters) {
    Map<UUID, Set<UUID>> nodes = new HashMap<>();
    db.query(
        "SELECT m.host_group_id, m.node_id FROM host_group_nodes m"
            + " JOIN host_groups h ON h.id = m.host_group_id WHERE h.datacenter_id = "
            + datacenter,
        parameters,
        row -> {
          nodes
              .computeIfAbsent(row.getObject(1, UUID.class), id -> new LinkedHashSet<>())
              .add(row.getObject(2, UUID.class));
        });
    return db.query(
        "SELECT * FROM placement_policies WHERE datacenter_id = " + datacenter + " ORDER BY name",
        parameters,
        (row, i) -> {
          UUID hostGroup = row.getObject("host_group_id", UUID.class);
          return new PolicyRule(
              row.getObject("id", UUID.class),
              row.getString("name"),
              hostGroup,
              nodes.getOrDefault(hostGroup, Set.of()),
              Effect.valueOf(row.getString("effect")),
              Strength.valueOf(row.getString("strength")),
              row.getBoolean("exclusive"),
              Set.copyOf(texts(row.getArray("os_types"))),
              ids(row.getArray("tenant_ids")),
              ids(row.getArray("template_ids")),
              ids(row.getArray("device_type_ids")));
        });
  }

  public List<PolicyRule> policiesOf(UUID datacenterId) {
    return policies(":datacenter", new MapSqlParameterSource("datacenter", datacenterId));
  }

  /** What stored VMs ask for. */
  public List<PlacementRequest> requests(Collection<UUID> vmIds) {
    MapSqlParameterSource vms = new MapSqlParameterSource("vms", vmIds);
    Map<UUID, List<DeviceNeed>> devices = new HashMap<>();
    db.query(
        "SELECT h.vm_id, t.id, t.name, t.source, t.more_sources, count(*) AS wanted"
            + " FROM vm_devices h"
            + " JOIN device_types t ON t.id = h.device_type_id WHERE h.vm_id IN (:vms)"
            + " GROUP BY h.vm_id, t.id ORDER BY t.name",
        vms,
        row -> {
          devices
              .computeIfAbsent(row.getObject("vm_id", UUID.class), id -> new ArrayList<>())
              .add(need(row, row.getInt("wanted")));
        });
    return db.query(
        "SELECT v.id, v.name, v.spec::text AS spec, v.content_item_id, g.tenant_id,"
            + " g.id AS grant_id, "
            + SHARE
            + ","
            + OS
            + " AS os, p.type::text AS provider_type,"
            + " (v.content_item_id IS NOT NULL OR v.install IS NOT NULL"
            + "   OR v.customization IS NOT NULL"
            + "   OR cardinality(COALESCE(v.attached_iso_item_ids, '{}')) > 0) AS has_images,"
            + " r.id AS group_id, r.name AS group_name, r.rule, r.strength,"
            + " t.name AS cpu_type, t.model, t.flags, t.vendor"
            + " FROM vms v"
            + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " JOIN datacenters d ON d.id = g.datacenter_id"
            + " LEFT JOIN node_clusters c ON c.id = d.node_cluster_id"
            + " LEFT JOIN providers p ON p.id = c.provider_id"
            + " LEFT JOIN content_items i ON i.id = v.content_item_id"
            + " LEFT JOIN placement_groups r ON r.id = v.placement_group_id"
            + " LEFT JOIN cpu_types t ON t.id = v.cpu_type_id"
            + " WHERE v.id IN (:vms)",
        vms,
        (row, i) -> request(row, devices));
  }

  private static DeviceNeed need(ResultSet row, int count) throws SQLException {
    List<String> sources = new ArrayList<>();
    sources.add(row.getString("source"));
    sources.addAll(texts(row.getArray("more_sources")));
    return new DeviceNeed(
        row.getObject("id", UUID.class), row.getString("name"), List.copyOf(sources), count);
  }

  /**
   * What an existing VM asks of its next node, without storage. Where its disks are now is for the
   * hypervisor to say.
   *
   * @param running whether it moves while it runs
   */
  public Optional<MoveRequest> moveRequest(UUID vmId, boolean running) {
    return db
        .query(
            "SELECT v.node_id, v.spec::text AS spec, v.cpu_type_id, p.type::text AS provider_type,"
                + " n.cpu_vendor, n.cpu_flags FROM vms v"
                + " LEFT JOIN nodes n ON n.id = v.node_id"
                + " LEFT JOIN providers p ON p.id = n.provider_id"
                + " WHERE v.id = :vm",
            new MapSqlParameterSource("vm", vmId),
            (row, i) -> {
              boolean libvirt = "LIBVIRT".equals(row.getString("provider_type"));
              JsonNode spec = JSON.readTree(row.getString("spec"));
              boolean hostCpu =
                  size(spec.path("compute").toString()).nestedVirtualization()
                      || (libvirt && row.getObject("cpu_type_id") == null);
              PlacementRequest vm = requests(List.of(vmId)).getFirst();
              return new MoveRequest(
                  new PlacementRequest(
                      vm.vmId(),
                      vm.name(),
                      vm.memoryMb(),
                      vm.cpus(),
                      vm.traits(),
                      vm.group(),
                      vm.cpuType(),
                      libvirt ? vm.devices() : sameSources(vm),
                      Set.of(),
                      vm.grantId(),
                      vm.guarantee()),
                  row.getObject("node_id", UUID.class),
                  running && hostCpu
                      ? new MoveRequest.HostCpu(
                          row.getString("cpu_vendor"), texts(row.getArray("cpu_flags")))
                      : null,
                  Map.of());
            })
        .stream()
        .findFirst();
  }

  /**
   * A move on Proxmox leaves the configuration of the VM as it is, and with it the name of each USB
   * mapping. So the new node needs the same mappings, and not only the same type.
   */
  private List<DeviceNeed> sameSources(PlacementRequest vm) {
    List<DeviceNeed> needs =
        new ArrayList<>(vm.devices().stream().filter(need -> !need.isUsb()).toList());
    record Held(UUID typeId, String typeName, String source) {}

    Map<Held, Integer> counts = new LinkedHashMap<>();
    vmDevices(List.of(vm.vmId())).stream()
        .filter(VmDevice::usb)
        .forEach(
            device ->
                counts.merge(
                    new Held(device.typeId(), device.typeName(), device.source()),
                    1,
                    Integer::sum));
    counts.forEach(
        (held, count) ->
            needs.add(
                new DeviceNeed(held.typeId(), held.typeName(), List.of(held.source()), count)));
    return needs;
  }

  private PlacementRequest request(ResultSet row, Map<UUID, List<DeviceNeed>> devicesByVm)
      throws SQLException {
    UUID id = row.getObject("id", UUID.class);
    String spec = row.getString("spec");
    VmComputeSize size = VmComputeSize.fromSpec(spec);
    JsonNode parsed = JSON.readTree(spec);
    UUID grantId = row.getObject("grant_id", UUID.class);
    List<DeviceNeed> devices = devicesByVm.getOrDefault(id, List.of());
    UUID group = row.getObject("group_id", UUID.class);
    return new PlacementRequest(
        id,
        row.getString("name"),
        size.memoryMb(),
        size.cpus(),
        new VmTraits(
            row.getString("os"),
            row.getObject("tenant_id", UUID.class),
            row.getObject("content_item_id", UUID.class),
            devices.stream().map(DeviceNeed::typeId).collect(Collectors.toSet())),
        group == null
            ? null
            : new GroupRule(
                group,
                row.getString("group_name"),
                GroupRule.Kind.valueOf(row.getString("rule")),
                Strength.valueOf(row.getString("strength"))),
        row.getString("cpu_type") == null
            ? null
            : new CpuNeed(
                row.getString("cpu_type"),
                row.getString("model"),
                Set.copyOf(texts(row.getArray("flags"))),
                row.getString("vendor")),
        devices,
        storages(parsed, row.getString("provider_type"), row.getBoolean("has_images")),
        grantId,
        Guarantee.of(share(grantId, row), size.cpus(), size.memoryMb(), parsed.path("compute")));
  }

  private Set<String> storages(JsonNode spec, String providerType, boolean hasImages) {
    if (providerType == null) {
      return Set.of();
    }
    boolean proxmox = "PROXMOX".equals(providerType);
    Set<String> storages = new LinkedHashSet<>();
    for (String name : DiskStorageNames.resolve(spec, providerType, overrides.get())) {
      storages.add(name.isBlank() ? (proxmox ? PROXMOX_DISKS : LIBVIRT_DISKS) : name);
    }
    if (hasImages) {
      storages.add(proxmox ? PROXMOX_IMAGES : LIBVIRT_DISKS);
    }
    return storages;
  }

  /** Writes down which device each slot of the VM got. */
  public void saveDevices(PlacedVm vm) {
    Map<UUID, List<HeldDevice>> byType = new HashMap<>();
    for (HeldDevice device : vm.devices()) {
      if (device.address() != null || UsbSource.isUsb(device.source())) {
        byType.computeIfAbsent(device.typeId(), type -> new ArrayList<>()).add(device);
      }
    }
    if (byType.isEmpty()) {
      return;
    }
    for (VmDevice slot : vmDevices(List.of(vm.id()))) {
      List<HeldDevice> picked = byType.getOrDefault(slot.typeId(), List.of());
      if (!picked.isEmpty()) {
        // One from the source that the slot has already, as in a move on Proxmox.
        HeldDevice device =
            picked.stream()
                .filter(found -> found.source().equals(slot.source()))
                .findFirst()
                .orElse(picked.getFirst());
        picked.remove(device);
        db.update(
            "UPDATE vm_devices SET address = :address, source = :source"
                + " WHERE vm_id = :vm AND slot = :slot",
            new MapSqlParameterSource("vm", vm.id())
                .addValue("slot", slot.slot())
                .addValue("address", device.address())
                .addValue("source", pickedSource(device)));
      }
    }
  }

  /** The type of a PCI device has only one source, which an administrator can correct. */
  private static String pickedSource(HeldDevice device) {
    return UsbSource.isUsb(device.source()) ? device.source() : null;
  }

  /** The devices of a VM in the order of its slots. */
  public List<AttachedDevice> devicesOf(UUID vmId) {
    return vmDevices(List.of(vmId)).stream().map(VmDevice::attached).toList();
  }

  /**
   * A device of a VM.
   *
   * @param source null for a USB device before the VM has a node
   * @param state {@code ADDING}, {@code REMOVING}, or null when nothing changes
   */
  public record VmDevice(
      UUID vmId,
      int slot,
      UUID typeId,
      String typeName,
      boolean usb,
      String source,
      String address,
      String state,
      Integer number) {

    public AttachedDevice attached() {
      return new AttachedDevice(typeName, source, address, number);
    }
  }

  /** In the order of their slots. */
  public List<VmDevice> vmDevices(Collection<UUID> vmIds) {
    return vmIds.isEmpty()
        ? List.of()
        : db.query(
            "SELECT h.*, t.name, t.kind, t.source AS type_source FROM vm_devices h"
                + " JOIN device_types t ON t.id = h.device_type_id WHERE h.vm_id IN (:vms)"
                + " ORDER BY h.vm_id, h.slot",
            new MapSqlParameterSource("vms", vmIds),
            (row, i) -> {
              boolean usb = "USB".equals(row.getString("kind"));
              String state = row.getString("state");
              Integer number = row.getObject("device_number", Integer.class);
              return new VmDevice(
                  row.getObject("vm_id", UUID.class),
                  row.getInt("slot"),
                  row.getObject("device_type_id", UUID.class),
                  row.getString("name"),
                  usb,
                  usb ? row.getString("source") : row.getString("type_source"),
                  row.getString("address"),
                  state,
                  number != null || "ADDING".equals(state) ? number : (Integer) row.getInt("slot"));
            });
  }

  /** Reserves a device for a VM that has a node. */
  public void addDevice(UUID vmId, int slot, HeldDevice device) {
    db.update(
        "INSERT INTO vm_devices (vm_id, slot, device_type_id, source, address, state)"
            + " VALUES (:vm, :slot, :type, :source, :address, 'ADDING')",
        new MapSqlParameterSource("vm", vmId)
            .addValue("slot", slot)
            .addValue("type", device.typeId())
            .addValue("source", pickedSource(device))
            .addValue("address", device.address()));
  }

  /**
   * @param state null when nothing changes any more
   */
  public void setDeviceState(UUID vmId, int slot, String state) {
    db.update(
        "UPDATE vm_devices SET state = :state WHERE vm_id = :vm AND slot = :slot",
        new MapSqlParameterSource("vm", vmId).addValue("slot", slot).addValue("state", state));
  }

  /** Writes down which number a new device got on the hypervisor. */
  public void setDeviceNumber(UUID vmId, int slot, Integer number) {
    db.update(
        "UPDATE vm_devices SET device_number = :number WHERE vm_id = :vm AND slot = :slot",
        new MapSqlParameterSource("vm", vmId)
            .addValue("slot", slot)
            .addValue("number", number, Types.INTEGER));
  }

  public void deleteDevice(UUID vmId, int slot) {
    db.update(
        "DELETE FROM vm_devices WHERE vm_id = :vm AND slot = :slot",
        new MapSqlParameterSource("vm", vmId).addValue("slot", slot));
  }

  /** The CPU model of the VM's CPU type, or null. */
  public String cpuModelOf(UUID vmId) {
    return db
        .queryForList(
            "SELECT t.model FROM cpu_types t JOIN vms v ON v.cpu_type_id = t.id WHERE v.id = :vm",
            new MapSqlParameterSource("vm", vmId),
            String.class)
        .stream()
        .findFirst()
        .orElse(null);
  }

  // What a request can name

  public record NamedType(UUID id, String name) {}

  public Optional<NamedType> cpuType(UUID datacenterId, String name) {
    return cpuType(
        "name = :name",
        new MapSqlParameterSource("datacenter", datacenterId).addValue("name", name));
  }

  public Optional<NamedType> defaultCpuType(UUID datacenterId) {
    return cpuType("is_default", new MapSqlParameterSource("datacenter", datacenterId));
  }

  private Optional<NamedType> cpuType(String condition, MapSqlParameterSource parameters) {
    return db
        .query(
            "SELECT id, name FROM cpu_types WHERE datacenter_id = :datacenter AND " + condition,
            parameters,
            (row, i) -> new NamedType(row.getObject("id", UUID.class), row.getString("name")))
        .stream()
        .findFirst();
  }

  /** The IDs of the device types of a datacenter, by name. */
  public Map<String, UUID> deviceTypes(UUID datacenterId) {
    Map<String, UUID> types = new HashMap<>();
    offeredDevices(datacenterId).forEach((name, type) -> types.put(name, type.typeId()));
    return types;
  }

  /** One device of each type of a datacenter, by the name of the type. */
  public Map<String, DeviceNeed> offeredDevices(UUID datacenterId) {
    Map<String, DeviceNeed> types = new HashMap<>();
    db.query(
        "SELECT id, name, source, more_sources FROM device_types WHERE datacenter_id = :datacenter",
        new MapSqlParameterSource("datacenter", datacenterId),
        row -> {
          types.put(row.getString("name"), need(row, 1));
        });
    return types;
  }

  /**
   * @param types one for each device
   */
  public void addDevices(UUID vmId, List<DeviceNeed> types) {
    int usb = 0;
    for (int slot = 0; slot < types.size(); slot++) {
      DeviceNeed type = types.get(slot);
      db.update(
          "INSERT INTO vm_devices (vm_id, slot, device_type_id, device_number)"
              + " VALUES (:vm, :slot, :type, :number)",
          new MapSqlParameterSource("vm", vmId)
              .addValue("slot", slot)
              .addValue("type", type.typeId())
              // The drivers number each kind on its own.
              .addValue("number", type.isUsb() ? usb++ : slot - usb));
    }
  }

  // Groups

  public boolean isGroupOf(UUID groupId, UUID grantId) {
    return exists(
        "id = :group AND tenant_datacenter_grant_id = :grant",
        new MapSqlParameterSource("group", groupId).addValue("grant", grantId));
  }

  public boolean hasGroupNamed(UUID grantId, String name) {
    return exists(
        "name = :name AND tenant_datacenter_grant_id = :grant",
        new MapSqlParameterSource("name", name).addValue("grant", grantId));
  }

  private boolean exists(String condition, MapSqlParameterSource parameters) {
    return Boolean.TRUE.equals(
        db.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM placement_groups WHERE " + condition + ")",
            parameters,
            Boolean.class));
  }

  /**
   * @param stackId the stack that it is deleted with, or null
   */
  public UUID createGroup(
      UUID grantId, UUID stackId, String name, GroupRule.Kind kind, Strength strength) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO placement_groups"
            + " (id, tenant_datacenter_grant_id, stack_id, name, rule, strength)"
            + " VALUES (:id, :grant, CAST(:stack AS uuid), :name, :rule, :strength)",
        new MapSqlParameterSource("id", id)
            .addValue("grant", grantId)
            .addValue("stack", stackId == null ? null : stackId.toString())
            .addValue("name", name)
            .addValue("rule", kind.name())
            .addValue("strength", strength.name()));
    return id;
  }

  /** The placement group of a VM as its tenant sees it. */
  public record GroupView(GroupRule rule, UUID stackId, Map<UUID, UUID> nodeByVm) {
    public GroupState state() {
      return GroupState.of(rule.kind(), nodeByVm.values());
    }
  }

  /** The groups with these IDs, and the node of each of their VMs, null when it has none yet. */
  public List<GroupView> groups(Collection<UUID> groupIds) {
    if (groupIds.isEmpty()) {
      return List.of();
    }
    MapSqlParameterSource groups = new MapSqlParameterSource("groups", groupIds);
    Map<UUID, Map<UUID, UUID>> vms = new HashMap<>();
    db.query(
        "SELECT v.placement_group_id, v.id, v.node_id FROM vms v"
            + " WHERE v.placement_group_id IN (:groups) AND"
            + EXISTS
            + "ORDER BY v.name",
        groups,
        row -> {
          vms.computeIfAbsent(row.getObject(1, UUID.class), id -> new java.util.LinkedHashMap<>())
              .put(row.getObject(2, UUID.class), row.getObject(3, UUID.class));
        });
    return db.query(
        "SELECT id, name, rule, strength, stack_id FROM placement_groups WHERE id IN (:groups)"
            + " ORDER BY name",
        groups,
        (row, i) -> {
          UUID id = row.getObject("id", UUID.class);
          return new GroupView(
              new GroupRule(
                  id,
                  row.getString("name"),
                  GroupRule.Kind.valueOf(row.getString("rule")),
                  Strength.valueOf(row.getString("strength"))),
              row.getObject("stack_id", UUID.class),
              vms.getOrDefault(id, Map.of()));
        });
  }

  public Map<UUID, UUID> groupIdsOf(Collection<UUID> vmIds) {
    Map<UUID, UUID> groups = new HashMap<>();
    db.query(
        "SELECT id, placement_group_id FROM vms"
            + " WHERE id IN (:vms) AND placement_group_id IS NOT NULL",
        new MapSqlParameterSource("vms", vmIds),
        row -> {
          groups.put(row.getObject(1, UUID.class), row.getObject(2, UUID.class));
        });
    return groups;
  }

  // Existing VMs and policies

  /** A VM of a datacenter as policies see it. */
  public record SettledVm(
      UUID id,
      String name,
      UUID tenantId,
      String tenantName,
      UUID nodeId,
      String nodeName,
      VmTraits traits) {}

  /** The VMs of a datacenter that are on a node. */
  public List<SettledVm> settledVms(UUID datacenterId) {
    return db.query(
        "SELECT v.id, v.name, g.tenant_id, o.name AS tenant, v.node_id, n.name AS node,"
            + " v.content_item_id,"
            + OS
            + " AS os, ARRAY(SELECT DISTINCT h.device_type_id FROM vm_devices h"
            + "   WHERE h.vm_id = v.id) AS device_types"
            + " FROM vms v"
            + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " JOIN tenants o ON o.id = g.tenant_id"
            + " JOIN nodes n ON n.id = v.node_id"
            + " LEFT JOIN content_items i ON i.id = v.content_item_id"
            + " WHERE g.datacenter_id = :datacenter AND"
            + EXISTS
            + "ORDER BY v.name",
        new MapSqlParameterSource("datacenter", datacenterId),
        (row, i) ->
            new SettledVm(
                row.getObject("id", UUID.class),
                row.getString("name"),
                row.getObject("tenant_id", UUID.class),
                row.getString("tenant"),
                row.getObject("node_id", UUID.class),
                row.getString("node"),
                new VmTraits(
                    row.getString("os"),
                    row.getObject("tenant_id", UUID.class),
                    row.getObject("content_item_id", UUID.class),
                    ids(row.getArray("device_types")))));
  }

  // What the hypervisor knows about guarantees

  /**
   * A VM that the hypervisor must treat otherwise than it does.
   *
   * @param applied what it was told last; null for nothing
   */
  public record VmToTune(
      UUID id,
      String name,
      String externalId,
      UUID grantId,
      UUID nodeId,
      String applied,
      VmTuning wanted) {}

  /** The VMs whose weight or minimum memory is not what their guarantees ask for. */
  public List<VmToTune> vmsToTune() {
    return db
        .query(
            "SELECT d.id, p.type::text AS provider_type FROM datacenters d"
                + " JOIN node_clusters c ON c.id = d.node_cluster_id"
                + " JOIN providers p ON p.id = c.provider_id"
                + " WHERE EXISTS (SELECT 1 FROM tenant_datacenter_grants g"
                + "   LEFT JOIN vms v ON v.tenant_datacenter_grant_id = g.id"
                + "     AND v.applied_tuning <> :default"
                + "   WHERE g.datacenter_id = d.id AND (v.id IS NOT NULL"
                + "     OR g.guaranteed_cpu_percent + g.guaranteed_memory_percent > 0))",
            new MapSqlParameterSource("default", VmTuning.DEFAULT.key()),
            (row, i) ->
                vmsToTune(
                    row.getObject("id", UUID.class),
                    "PROXMOX".equals(row.getString("provider_type"))))
        .stream()
        .flatMap(List::stream)
        .toList();
  }

  private List<VmToTune> vmsToTune(UUID datacenterId, boolean reclaims) {
    MapSqlParameterSource datacenter = new MapSqlParameterSource("datacenter", datacenterId);
    CapacityRules rules = rules(":datacenter", datacenter);
    return db
        .query(
            "SELECT v.id, v.name, v.external_id, v.node_id, v.applied_tuning,"
                + " v.spec #>> '{compute}' AS size, g.id AS grant_id, "
                + SHARE
                + ", EXISTS (SELECT 1 FROM vm_devices h JOIN device_types t"
                + "   ON t.id = h.device_type_id WHERE h.vm_id = v.id AND t.kind = 'PCI')"
                + " AS locks_memory"
                + " FROM vms v JOIN tenant_datacenter_grants g"
                + " ON g.id = v.tenant_datacenter_grant_id"
                + " WHERE g.datacenter_id = :datacenter AND v.external_id IS NOT NULL"
                + " AND v.status::text IN ('ACTIVE', 'STOPPED', 'SUSPENDED')"
                // Its size or settings may be about to change.
                + " AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.target_entity_id = v.id"
                + "   AND j.status::text IN ('PENDING', 'RUNNING'))"
                + " ORDER BY v.node_id, v.name",
            datacenter,
            (row, i) -> {
              UUID grantId = row.getObject("grant_id", UUID.class);
              String compute = row.getString("size");
              VmComputeSize size = size(compute);
              Guarantee guarantee = guarantee(share(grantId, row), size, compute);
              return new VmToTune(
                  row.getObject("id", UUID.class),
                  row.getString("name"),
                  row.getString("external_id"),
                  grantId,
                  row.getObject("node_id", UUID.class),
                  row.getString("applied_tuning"),
                  rules.tuning(
                      guarantee,
                      size.cpus(),
                      size.memoryMb(),
                      reclaims && !row.getBoolean("locks_memory")));
            })
        .stream()
        // A VM that was never touched has the defaults already.
        .filter(vm -> !(vm.applied() == null && vm.wanted().equals(VmTuning.DEFAULT)))
        .filter(vm -> !vm.wanted().key().equals(vm.applied()))
        .toList();
  }

  /** Writes down what the hypervisor got, unless the VM was put back to an older state since. */
  public void tuned(VmToTune vm) {
    db.update(
        "UPDATE vms SET applied_tuning = :tuning WHERE id = :vm"
            + " AND applied_tuning IS NOT DISTINCT FROM CAST(:before AS text)",
        new MapSqlParameterSource("vm", vm.id())
            .addValue("tuning", vm.wanted().key())
            .addValue("before", vm.applied()));
  }

  // The hypervisor's own reading

  /**
   * A VM that Muxon manages.
   *
   * @param name what Muxon calls it
   * @param externalId null while it is being created
   * @param adopted whether it was created outside Muxon
   * @param devices what Muxon gave it
   */
  public record ManagedVm(
      UUID id,
      String name,
      String externalId,
      UUID nodeId,
      boolean adopted,
      List<HeldDevice> devices) {}

  public List<ManagedVm> managedVms(UUID providerId) {
    MapSqlParameterSource provider = new MapSqlParameterSource("provider", providerId);
    String from =
        " FROM vms v"
            + " JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id"
            + " JOIN datacenters d ON d.id = g.datacenter_id"
            + " JOIN node_clusters c ON c.id = d.node_cluster_id"
            + " WHERE c.provider_id = :provider AND"
            + EXISTS;
    Map<UUID, List<HeldDevice>> devices = new HashMap<>();
    db.query(
        "SELECT h.vm_id, t.id, COALESCE(h.source, t.source) AS source, h.address"
            + " FROM vm_devices h JOIN device_types t ON t.id = h.device_type_id"
            + " WHERE h.vm_id IN (SELECT v.id"
            + from
            + ")",
        provider,
        row -> {
          devices
              .computeIfAbsent(row.getObject("vm_id", UUID.class), id -> new ArrayList<>())
              .add(held(row));
        });
    return db.query(
        "SELECT v.id, v.name, v.external_id, v.node_id, v.adopted_at IS NOT NULL AS adopted" + from,
        provider,
        (row, i) ->
            new ManagedVm(
                row.getObject("id", UUID.class),
                row.getString("name"),
                row.getString("external_id"),
                row.getObject("node_id", UUID.class),
                row.getBoolean("adopted"),
                devices.getOrDefault(row.getObject("id", UUID.class), List.of())));
  }

  /**
   * Follows a VM that was moved outside Muxon. While Muxon moves it, the hypervisor may show it on
   * either node, and what was read before the end of a move no longer holds.
   *
   * @param readAt when the hypervisor was asked
   * @return whether the VM was there and is stored on another node now
   */
  public boolean moved(ManagedVm vm, UUID nodeId, Instant readAt) {
    return db.update(
            "UPDATE vms SET node_id = :node, updated_at = now()"
                + " WHERE id = :vm AND external_id = :external"
                + " AND NOT EXISTS (SELECT 1 FROM vm_moves m WHERE m.vm_id = vms.id"
                + "   AND (m.state = 'RUNNING' OR (m.started_at IS NOT NULL AND m.ended_at > :read)))"
                + " AND node_id IS NOT DISTINCT FROM CAST(:before AS uuid)",
            new MapSqlParameterSource("vm", vm.id())
                .addValue("external", vm.externalId())
                .addValue("node", nodeId)
                .addValue("read", Timestamp.from(readAt))
                .addValue("before", vm.nodeId() == null ? null : vm.nodeId().toString()))
        > 0;
  }

  // The note on the hypervisor

  /** A VM that does not say on the hypervisor that Muxon manages it. */
  public record VmToMark(UUID id, String name, String externalId, UUID grantId, UUID nodeId) {}

  /** VMs that Muxon created and has not marked yet. Adopted ones are left as they are. */
  public List<VmToMark> vmsToMark(int limit) {
    return db.query(
        "SELECT v.id, v.name, v.external_id, v.tenant_datacenter_grant_id, v.node_id FROM vms v"
            + " WHERE v.marked_at IS NULL AND v.adopted_at IS NULL AND v.external_id IS NOT NULL"
            + " AND v.status::text IN ('ACTIVE', 'STOPPED', 'SUSPENDED')"
            + " AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.target_entity_id = v.id"
            + "   AND j.status::text IN ('PENDING', 'RUNNING'))"
            + " ORDER BY v.node_id, v.name LIMIT :limit",
        new MapSqlParameterSource("limit", limit),
        (row, i) ->
            new VmToMark(
                row.getObject("id", UUID.class),
                row.getString("name"),
                row.getString("external_id"),
                row.getObject("tenant_datacenter_grant_id", UUID.class),
                row.getObject("node_id", UUID.class)));
  }

  public void marked(UUID vmId) {
    db.update(
        "UPDATE vms SET marked_at = now() WHERE id = :vm", new MapSqlParameterSource("vm", vmId));
  }

  private static List<String> texts(Array array) throws SQLException {
    return array == null ? null : List.of((String[]) array.getArray());
  }

  private static Set<UUID> ids(Array array) throws SQLException {
    return Set.of((UUID[]) array.getArray());
  }
}
