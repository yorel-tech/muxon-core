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

import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.NodeDevices;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;

/** The disk, interface and hostdev elements of a libvirt domain. */
final class LibvirtDeviceXml {

  private static final Pattern DISK = Pattern.compile("(?s)<disk\\b.*?</disk>");
  private static final Pattern INTERFACE = Pattern.compile("(?s)<interface\\b.*?</interface>");
  private static final Pattern SOURCE_FILE = Pattern.compile("<source[^>]*\\bfile=['\"]([^'\"]+)");

  private static final Pattern HOSTDEV = Pattern.compile("(?s)<hostdev\\b.*?</hostdev>");
  private static final Pattern SOURCE = Pattern.compile("(?s)<source\\b.*?</source>");

  private static final Pattern PCI_ADDRESS =
      Pattern.compile("([0-9a-f]{4}):([0-9a-f]{2}):([0-9a-f]{2})\\.([0-7])");

  private LibvirtDeviceXml() {}

  static String disk(String path, String target) {
    return "<disk type='file' device='disk'>"
        + "<driver name='qemu' type='qcow2' cache='writeback'/>"
        + "<source file='"
        + escape(path)
        + "'/><target dev='"
        + target
        + "' bus='virtio'/></disk>";
  }

  static String nic(ResolvedNicAttachment nic) {
    boolean bridge =
        nic != null && nic.attachmentType() == ResolvedNicAttachment.AttachmentType.BRIDGE;
    String source =
        bridge
            ? nic.bridgeName()
            : nic != null && nic.networkName() != null ? nic.networkName() : "default";
    String type = bridge ? "bridge" : "network";
    StringBuilder xml = new StringBuilder("<interface type='" + type + "'>\n");
    xml.append("      <source ").append(type).append("='").append(escape(source)).append("'/>\n");
    if (nic != null && nic.macAddress() != null) {
      xml.append("      <mac address='").append(escape(nic.macAddress())).append("'/>\n");
    }
    xml.append("      <model type='virtio'/>\n    </interface>");
    return xml.toString();
  }

  /**
   * @param address such as {@code 0000:01:00.0}
   */
  static String hostDevice(String address) {
    Matcher parts = PCI_ADDRESS.matcher(address == null ? "" : address);
    if (!parts.matches()) {
      throw new IllegalArgumentException("Not a PCI address: " + address);
    }
    return "<hostdev mode='subsystem' type='pci' managed='yes'><source><address domain='0x"
        + parts.group(1)
        + "' bus='0x"
        + parts.group(2)
        + "' slot='0x"
        + parts.group(3)
        + "' function='0x"
        + parts.group(4)
        + "'/></source></hostdev>";
  }

  /** The elements for the devices that are passed through to a VM. */
  static List<String> hostDevices(Connect connection, List<AttachedDevice> devices)
      throws LibvirtException {
    List<LibvirtUsb> usb =
        devices.stream().anyMatch(AttachedDevice::isUsb)
            ? LibvirtHardware.usb(connection)
            : List.of();
    List<String> elements = new ArrayList<>();
    for (AttachedDevice device : devices) {
      elements.add(
          device.isUsb()
              ? LibvirtUsb.xml(device, usb, connection.getLibVirVersion())
              : hostDevice(device.address()));
    }
    return elements;
  }

  /** All devices of the server that are passed through. */
  static List<String> hostDevicesIn(String domainXml) {
    return elements(HOSTDEV, domainXml);
  }

  static Optional<String> findHostDevice(
      String domainXml, AttachedDevice device, List<LibvirtUsb> usb) {
    NodeDevices wanted = new NodeDevices(device.source(), null, List.of(device.address()));
    return hostDevicesIn(domainXml).stream()
        .filter(
            element -> {
              DeviceUse use = LibvirtHardware.use(LibvirtHardware.parse(element), usb);
              return use != null && wanted.isUsedBy(use);
            })
        .findFirst();
  }

  /** What tells a device apart from others, without its place in the guest. */
  static String hostDeviceSource(String element) {
    Matcher source = SOURCE.matcher(element);
    return source.find() ? source.group().replaceAll("\\s+", " ").replace('"', '\'') : element;
  }

  /** The domain's disk with this target name, such as {@code vdb}. */
  static Optional<String> findDisk(String domainXml, String target) {
    return elements(DISK, domainXml).stream()
        .filter(
            disk ->
                disk.contains("<target dev='" + target + "'")
                    || disk.contains("<target dev=\"" + target + "\""))
        .findFirst();
  }

  static Optional<String> sourceFile(String diskXml) {
    Matcher matcher = SOURCE_FILE.matcher(diskXml);
    return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
  }

  /**
   * The interface to remove: the one with the MAC address, or else the one in {@code position}
   * while the domain still has all {@code nicCount} of them. Empty when it is already gone.
   */
  static Optional<String> findNic(String domainXml, String macAddress, int position, int nicCount) {
    List<String> nics = elements(INTERFACE, domainXml);
    if (macAddress != null) {
      String mac = macAddress.toLowerCase(java.util.Locale.ROOT);
      return nics.stream()
          .filter(nic -> nic.toLowerCase(java.util.Locale.ROOT).contains(mac))
          .findFirst();
    }
    return nics.size() >= nicCount && position < nics.size()
        ? Optional.of(nics.get(position))
        : Optional.empty();
  }

  private static final Pattern HOST_DEVICE =
      Pattern.compile("(?s)[ \\t]*<hostdev\\b.*?</hostdev>\\n?");
  private static final Pattern NETWORK = Pattern.compile("<source[^>]*\\bnetwork=['\"]([^'\"]+)");
  private static final Pattern UUID = Pattern.compile("<uuid>([^<]+)</uuid>");

  /**
   * The files behind the domain's drives.
   *
   * @param device {@code disk} or {@code cdrom}
   */
  static List<String> sourceFiles(String domainXml, String device) {
    Pattern kind = Pattern.compile("<disk\\b[^>]*\\bdevice=['\"]" + device + "['\"]");
    return elements(DISK, domainXml).stream()
        .filter(disk -> kind.matcher(disk).find())
        .flatMap(disk -> sourceFile(disk).stream())
        .map(LibvirtDeviceXml::unescape)
        .toList();
  }

  /** The networks that the domain's interfaces are in, without bridges. */
  static List<String> networks(String domainXml) {
    return elements(INTERFACE, domainXml).stream()
        .map(NETWORK::matcher)
        .filter(Matcher::find)
        .map(matcher -> unescape(matcher.group(1)))
        .distinct()
        .toList();
  }

  static String uuid(String domainXml) {
    Matcher matcher = UUID.matcher(domainXml);
    if (!matcher.find()) {
      throw new IllegalStateException("The domain has no UUID");
    }
    return matcher.group(1).trim();
  }

  /** The domain with these hostdev elements in place of those it has. */
  static String withHostDevices(String domainXml, List<String> elements) {
    StringBuilder devices = new StringBuilder();
    elements.forEach(element -> devices.append(element).append('\n'));
    return HOST_DEVICE
        .matcher(domainXml)
        .replaceAll("")
        .replace("</devices>", devices + "</devices>");
  }

  static String unescape(String value) {
    return value == null
        ? null
        : value
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&");
  }

  private static List<String> elements(Pattern pattern, String xml) {
    List<String> found = new ArrayList<>();
    Matcher matcher = pattern.matcher(xml);
    while (matcher.find()) {
      found.add(matcher.group());
    }
    return found;
  }

  private static String escape(String value) {
    return value.replace("&", "&amp;").replace("'", "&apos;").replace("<", "&lt;");
  }
}
