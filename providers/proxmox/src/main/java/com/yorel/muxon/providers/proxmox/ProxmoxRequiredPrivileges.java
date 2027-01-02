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
package com.yorel.muxon.providers.proxmox;

import java.util.List;

/**
 * Least-privilege contract for Proxmox API credentials.
 *
 * <p>Single source of truth for the capability probes in {@link ProxmoxClusterInspector} and the
 * example token role in {@code dev-docs/providers/proxmox-api-token-roles.md}. Privilege names
 * follow the PVE {@code pveum} vocabulary; probes check the effective permission map from {@code
 * GET /access/permissions} (no params = own permissions) instead of attempting mutations.
 *
 * <p>Notable PVE semantics baked in here:
 *
 * <ul>
 *   <li>Cluster firewall reads need {@code Sys.Audit} on {@code /}; all cluster firewall writes
 *       (groups, rules, IP sets, options) need {@code Sys.Modify} on {@code /} — PVE cannot scope
 *       firewall rights to a URI prefix.
 *   <li>SDN fabric management needs {@code SDN.Allocate}; viewing needs {@code SDN.Audit}.
 *   <li>Muxon never writes node {@code /etc/network/interfaces}, so {@code Sys.Modify} is required
 *       only for firewall management, never for bridge/VLAN attachment.
 *   <li>VMs attached to SDN VNets additionally need {@code SDN.Use}; it is part of the example role
 *       but not probed (it is evaluated per-VNet path at provisioning time).
 * </ul>
 */
public final class ProxmoxRequiredPrivileges {

  /**
   * One capability probe: a privilege expected on a path for an operation.
   *
   * @param sdnOnly when true the probe applies only in SDN realization mode
   */
  public record CapabilityProbe(
      String id, String privilege, String path, String operation, boolean sdnOnly) {}

  /** Audit cluster nodes and interfaces (read-only discovery). */
  public static final CapabilityProbe AUDIT_NODES =
      new CapabilityProbe(
          "audit-nodes", "Sys.Audit", "/", "audit cluster nodes and interfaces", false);

  /** Audit SDN zones, VNets, and subnets. */
  public static final CapabilityProbe AUDIT_SDN =
      new CapabilityProbe("audit-sdn", "SDN.Audit", "/", "audit SDN zones and VNets", true);

  /** Audit cluster firewall groups, rules, and IP sets. */
  public static final CapabilityProbe AUDIT_FIREWALL =
      new CapabilityProbe(
          "audit-firewall", "Sys.Audit", "/", "audit cluster firewall state", false);

  /** Create/update SDN zones, VNets, subnets, and run the cluster SDN apply. */
  public static final CapabilityProbe MUTATE_SDN =
      new CapabilityProbe(
          "mutate-sdn", "SDN.Allocate", "/", "manage SDN zones, VNets, subnets, and applies", true);

  /** Attach and rewire VM NICs ({@code PUT .../qemu/{vmid}/config}). */
  public static final CapabilityProbe MUTATE_VM_NETWORK =
      new CapabilityProbe(
          "mutate-vm-network", "VM.Config.Network", "/", "attach and rewire VM NICs", false);

  /** Set VM firewall options and VM-scope firewall rules. */
  public static final CapabilityProbe MUTATE_VM_OPTIONS =
      new CapabilityProbe(
          "mutate-vm-options",
          "VM.Config.Options",
          "/",
          "manage VM firewall options and rules",
          false);

  /** Manage cluster firewall groups, rules, IP sets, and options. */
  public static final CapabilityProbe MUTATE_FIREWALL =
      new CapabilityProbe(
          "mutate-firewall", "Sys.Modify", "/", "manage cluster firewall objects", false);

  /** Every probe the readiness check can evaluate, in stable order. */
  public static final List<CapabilityProbe> PROBES =
      List.of(
          AUDIT_NODES,
          AUDIT_SDN,
          AUDIT_FIREWALL,
          MUTATE_SDN,
          MUTATE_VM_NETWORK,
          MUTATE_VM_OPTIONS,
          MUTATE_FIREWALL);

  /**
   * Rights that only backups need, which are an Enterprise feature. Without them everything else
   * works, so the readiness check only warns about them. {@code Sys.Modify}, which backup jobs need
   * too, is among {@link #PROBES}.
   */
  public static final List<CapabilityProbe> BACKUP_PROBES =
      List.of(
          new CapabilityProbe("backup-vms", "VM.Backup", "/vms", "back up and restore VMs", false),
          new CapabilityProbe(
              "backup-storage",
              "Datastore.AllocateSpace",
              "/storage",
              "write backups to a storage",
              false),
          new CapabilityProbe(
              "backup-retention",
              "Datastore.Allocate",
              "/storage",
              "set how long backups are kept, and delete them",
              false));

  /**
   * Rights that only USB devices and GPUs for VMs need. The readiness check only warns about them.
   */
  public static final List<CapabilityProbe> DEVICE_PROBES =
      List.of(
          new CapabilityProbe(
              "audit-devices", "Mapping.Audit", "/mapping/pci", "see PCI resource mappings", false),
          new CapabilityProbe(
              "use-devices", "Mapping.Use", "/mapping/pci", "give VMs mapped PCI devices", false),
          new CapabilityProbe(
              "audit-usb-devices",
              "Mapping.Audit",
              "/mapping/usb",
              "see USB resource mappings",
              false),
          new CapabilityProbe(
              "use-usb-devices",
              "Mapping.Use",
              "/mapping/usb",
              "give VMs mapped USB devices",
              false));

  /** Only moving VMs needs it, so the readiness check warns when it is missing. */
  public static final List<CapabilityProbe> MOVE_PROBES =
      List.of(
          new CapabilityProbe(
              "move-vms", "VM.Migrate", "/vms", "move VMs to another server", false));

  /** Example least-privilege role; see the token-roles doc for {@code pveum} commands. */
  public record ExampleRole(String name, List<String> privileges) {}

  public static ExampleRole exampleRole() {
    return new ExampleRole(
        "MuxonNetAdmin",
        List.of(
            "Sys.Audit",
            "SDN.Audit",
            "SDN.Allocate",
            "SDN.Use",
            "VM.Audit",
            "VM.Config.Network",
            "VM.Config.Options",
            "Sys.Modify"));
  }

  private ProxmoxRequiredPrivileges() {}
}
