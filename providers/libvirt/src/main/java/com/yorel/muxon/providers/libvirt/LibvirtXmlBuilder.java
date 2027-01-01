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
package com.yorel.muxon.providers.libvirt;

import com.yorel.muxon.providers.CustomizationSeed;
import com.yorel.muxon.providers.IsoAttachment;
import com.yorel.muxon.providers.VmComputeSize;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Builds Libvirt XML domain definitions from VmSpec.
 *
 * <p>Converts Muxon VM specifications to Libvirt-compatible XML format for domain creation.
 */
public class LibvirtXmlBuilder {

  /** Drive of the ISO a VM installs from. */
  public static final String INSTALL_ISO_DEVICE = "sda";

  /** Default disk size in GiB when not specified in spec. */
  static final long DEFAULT_DISK_CAPACITY_MIB = 10 * 1024L;

  /**
   * Builds complete Libvirt domain XML for VM creation.
   *
   * @param vmId The VM ID
   * @param spec The VM specification JSON string
   * @return Libvirt domain XML string
   */
  public static String buildDomainXml(UUID vmId, String spec) {
    return buildDomainXml(vmId, spec, "/var/lib/libvirt/images/vm-" + vmId + ".qcow2", List.of());
  }

  /**
   * Builds complete Libvirt domain XML for VM creation with an explicit disk path. Use this when
   * the disk image is created via a storage pool (e.g. StorageVol.getPath()).
   *
   * @param vmId The VM ID
   * @param spec The VM specification JSON string
   * @param diskPath Absolute path to the qcow2 disk file on the hypervisor
   * @return Libvirt domain XML string
   */
  public static String buildDomainXml(UUID vmId, String spec, String diskPath) {
    return buildDomainXml(vmId, spec, diskPath, List.of());
  }

  /**
   * Builds domain XML with optional ISO CD-ROM devices and optional customization seed. {@link
   * IsoAttachment#deviceName()} selects the guest target dev (e.g. sdc); when null, assigns sdc,
   * sdd, ...
   */
  public static String buildDomainXml(
      UUID vmId, String spec, String diskPath, List<IsoAttachment> isoAttachments) {
    return buildDomainXml(vmId, spec, diskPath, isoAttachments, null, false);
  }

  /**
   * Full builder with customization seed and guest-agent flag.
   *
   * @param customizationSeed When non-null, appends a second CD-ROM at {@code sdb} with the seed
   *     ISO.
   * @param enableGuestAgent When true, adds the QGA virtio-serial channel.
   */
  public static String buildDomainXml(
      UUID vmId,
      String spec,
      String diskPath,
      List<IsoAttachment> isoAttachments,
      CustomizationSeed customizationSeed,
      boolean enableGuestAgent) {
    return buildDomainXml(
        vmId, spec, List.of(diskPath), isoAttachments, customizationSeed, enableGuestAgent, null);
  }

  /**
   * Full builder with subnet-resolved NIC attachment. When {@code resolvedNic} is non-null, uses
   * the resolved network/bridge instead of 'default'.
   *
   * @param diskPaths The VM's disks in guest order; it boots from the first.
   * @param resolvedNic Resolved NIC attachment from NetworkProvider.resolveNicAttachment(); falls
   *     back to {@code <source network='default'/>} if null (legacy path for VMs without subnet_id)
   */
  public static String buildDomainXml(
      UUID vmId,
      String spec,
      List<String> diskPaths,
      List<IsoAttachment> isoAttachments,
      CustomizationSeed customizationSeed,
      boolean enableGuestAgent,
      ResolvedNicAttachment resolvedNic) {
    return buildDomainXmlWithNics(
        vmId,
        spec,
        diskPaths,
        isoAttachments,
        customizationSeed,
        enableGuestAgent,
        resolvedNic == null ? List.of() : List.of(resolvedNic));
  }

  /** As above, with one interface for each attachment, in order. */
  public static String buildDomainXmlWithNics(
      UUID vmId,
      String spec,
      List<String> diskPaths,
      List<IsoAttachment> isoAttachments,
      CustomizationSeed customizationSeed,
      boolean enableGuestAgent,
      List<ResolvedNicAttachment> nics) {
    return buildDomainXml(
        vmId,
        spec,
        diskPaths,
        isoAttachments,
        customizationSeed,
        enableGuestAgent,
        nics,
        null,
        List.of());
  }

  /**
   * As above, with the hardware that the VM asks for.
   *
   * @param cpuModel null for the CPU of the host
   * @param hostDevices the elements from {@link LibvirtDeviceXml#hostDevices}
   */
  public static String buildDomainXml(
      UUID vmId,
      String spec,
      List<String> diskPaths,
      List<IsoAttachment> isoAttachments,
      CustomizationSeed customizationSeed,
      boolean enableGuestAgent,
      List<ResolvedNicAttachment> nics,
      String cpuModel,
      List<String> hostDevices) {
    List<IsoAttachment> isos = isoAttachments == null ? List.of() : isoAttachments;
    boolean anyBootableIso = isos.stream().anyMatch(IsoAttachment::bootable);

    VmComputeSize size = VmComputeSize.fromSpec(spec);
    StringBuilder xml = new StringBuilder();
    xml.append("<domain type='kvm'>\n");
    xml.append("  <name>vm-").append(vmId).append("</name>\n");
    xml.append("  <uuid>").append(vmId).append("</uuid>\n");
    xml.append("  <memory unit='MiB'>").append(size.memoryMb()).append("</memory>\n");
    xml.append("  <vcpu>").append(size.cpus()).append("</vcpu>\n");
    xml.append("  <os>\n");
    // Passing a device through as PCI Express needs q35.
    String machine =
        hostDevices.stream().anyMatch(device -> device.contains("type='pci'")) ? "q35" : "pc";
    xml.append("    <type arch='x86_64' machine='").append(machine).append("'>hvm</type>\n");
    boolean installs = isos.stream().anyMatch(i -> INSTALL_ISO_DEVICE.equals(i.deviceName()));
    if (installs) {
      // Disk first, so the installer does not run again after it has installed.
      xml.append("    <boot dev='hd'/>\n");
      xml.append("    <boot dev='cdrom'/>\n");
    } else if (anyBootableIso) {
      xml.append("    <boot dev='cdrom'/>\n");
      xml.append("    <boot dev='hd'/>\n");
    } else {
      xml.append("    <boot dev='hd'/>\n");
    }
    xml.append("  </os>\n");
    xml.append("  <features>\n");
    xml.append("    <acpi/>\n");
    xml.append("    <apic/>\n");
    xml.append("  </features>\n");
    if (cpuModel == null || size.nestedVirtualization()) {
      // The host's CPU, so nested virtualization needs no extra setting here.
      xml.append("  <cpu mode='host-passthrough'>\n");
      xml.append("  </cpu>\n");
    } else {
      xml.append("  <cpu mode='custom' match='exact' check='partial'>\n");
      xml.append("    <model fallback='forbid'>")
          .append(escapeXmlText(cpuModel))
          .append("</model>\n");
      xml.append("  </cpu>\n");
    }
    xml.append("  <clock offset='utc'>\n");
    xml.append("  </clock>\n");
    xml.append("  <on_poweroff>destroy</on_poweroff>\n");
    xml.append("  <on_reboot>restart</on_reboot>\n");
    xml.append("  <on_crash>restart</on_crash>\n");
    xml.append("  <devices>\n");

    List<String> usedTargets = new ArrayList<>();
    for (int i = 0; i < diskPaths.size(); i++) {
      String target = diskDevice(i);
      usedTargets.add(target);
      xml.append("    <disk type='file' device='disk'>\n");
      xml.append("      <driver name='qemu' type='qcow2' cache='writeback'/>\n");
      xml.append("      <source file='").append(escapeXmlAttr(diskPaths.get(i))).append("'/>\n");
      xml.append("      <target dev='").append(target).append("' bus='virtio'/>\n");
      xml.append("    </disk>\n");
    }

    int autoIdx = 0;
    String[] fallbackDevs = {"sdc", "sdd", "sde", "sdf"};
    for (IsoAttachment iso : isos) {
      String dev = iso.deviceName();
      if (dev == null || dev.isBlank()) {
        dev = fallbackDevs[Math.min(autoIdx++, fallbackDevs.length - 1)];
      }
      while (usedTargets.contains(dev)) {
        dev = fallbackDevs[Math.min(autoIdx++, fallbackDevs.length - 1)];
      }
      usedTargets.add(dev);
      xml.append("    <disk type='file' device='cdrom'>\n");
      xml.append("      <driver name='qemu' type='raw'/>\n");
      xml.append("      <source file='").append(escapeXmlAttr(iso.isoPath())).append("'/>\n");
      xml.append("      <target dev='").append(escapeXmlText(dev)).append("' bus='sata'/>\n");
      xml.append("      <readonly/>\n");
      xml.append("    </disk>\n");
    }

    // Customization seed ISO (always on sdb — before user ISOs which start at sdc)
    if (customizationSeed != null) {
      xml.append("    <disk type='file' device='cdrom'>\n");
      xml.append("      <driver name='qemu' type='raw'/>\n");
      xml.append("      <source file='")
          .append(escapeXmlAttr(customizationSeed.isoPath()))
          .append("'/>\n");
      xml.append("      <target dev='sdb' bus='sata'/>\n");
      xml.append("      <readonly/>\n");
      xml.append("    </disk>\n");
      usedTargets.add("sdb");
    }

    // One interface per resolved attachment; a VM without any gets the default network
    for (ResolvedNicAttachment nic :
        nics.isEmpty() ? Arrays.asList(new ResolvedNicAttachment[1]) : nics) {
      xml.append("    ").append(LibvirtDeviceXml.nic(nic)).append("\n");
    }

    if (hostDevices.stream().anyMatch(device -> device.contains("type='usb'"))) {
      // The default controller has two slow ports.
      xml.append("    <controller type='usb' model='qemu-xhci' ports='15'/>\n");
    }
    for (String device : hostDevices) {
      xml.append("    ").append(device).append("\n");
    }

    xml.append("    <console type='pty'>\n");
    xml.append("      <target type='serial' port='0'/>\n");
    xml.append("    </console>\n");

    // QEMU guest agent virtio-serial channel
    if (enableGuestAgent || customizationSeed != null) {
      xml.append("    <channel type='unix'>\n");
      xml.append("      <target type='virtio' name='org.qemu.guest_agent.0'/>\n");
      xml.append("    </channel>\n");
      xml.append("    <rng model='virtio'>\n");
      xml.append("      <backend model='random'>/dev/urandom</backend>\n");
      xml.append("    </rng>\n");
    }

    xml.append("  </devices>\n");
    xml.append("</domain>\n");

    return xml.toString();
  }

  /** Name of the n-th disk: vda to vdz, then vdaa, vdab and so on. */
  static String diskDevice(int index) {
    String last = String.valueOf((char) ('a' + index % 26));
    return "vd" + (index < 26 ? "" : (char) ('a' + index / 26 - 1)) + last;
  }

  public static String cdromAttachXml(String isoPath, String targetDev) {
    String dev = targetDev != null && !targetDev.isBlank() ? targetDev : "sdc";
    return "<disk type='file' device='cdrom'>"
        + "<driver name='qemu' type='raw'/>"
        + "<source file='"
        + escapeXmlAttr(isoPath)
        + "'/>"
        + "<target dev='"
        + escapeXmlText(dev)
        + "' bus='sata'/>"
        + "<readonly/>"
        + "</disk>";
  }

  /**
   * Builds storage volume XML for creating a qcow2 disk in a libvirt storage pool.
   *
   * @param volumeName Name of the volume (e.g. vm-{uuid}.qcow2)
   * @param capacityMib Capacity in MiB
   * @return Volume XML for storageVolCreateXML
   */
  public static String buildVolumeXml(String volumeName, long capacityMib) {
    return "<volume>\n"
        + "  <name>"
        + escapeXmlText(volumeName)
        + "</name>\n"
        + "  <capacity unit='MiB'>"
        + capacityMib
        + "</capacity>\n"
        + "  <target><format type='qcow2'/></target>\n"
        + "</volume>";
  }

  private static String escapeXmlAttr(String value) {
    if (value == null) return "";
    return value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;");
  }

  private static String escapeXmlText(String value) {
    if (value == null) return "";
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }
}
