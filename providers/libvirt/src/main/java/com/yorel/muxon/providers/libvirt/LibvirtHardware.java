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

import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeHardware;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.libvirt.Connect;
import org.libvirt.Device;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.libvirt.jna.CString;
import org.libvirt.jna.ConnectionPointer;
import org.libvirt.jna.Libvirt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/** Reads the CPUs, the PCI devices and the guests of one libvirt host. */
final class LibvirtHardware {

  private static final Logger log = LoggerFactory.getLogger(LibvirtHardware.class);

  private static final int EXPAND_FEATURES = 1;

  /** PCI bridges and what is part of the board. Nobody gives these to a VM. */
  private static final List<String> BOARD_CLASSES = List.of("0x05", "0x06", "0x08", "0x11");

  /** Models that current libvirt versions know. The binding cannot ask the host for its list. */
  private static final Map<String, List<String>> MODELS =
      Map.of(
          "INTEL",
          List.of(
              "Nehalem",
              "Westmere",
              "SandyBridge",
              "IvyBridge",
              "Haswell-noTSX",
              "Broadwell-noTSX",
              "Skylake-Server-noTSX-IBRS",
              "Cascadelake-Server-noTSX",
              "Icelake-Server-noTSX",
              "SapphireRapids"),
          "AMD",
          List.of("EPYC", "EPYC-Rome", "EPYC-Milan", "EPYC-Genoa"));

  private LibvirtHardware() {}

  /**
   * @return null when the host does not say
   */
  static NodeHardware read(Connect connection, int sockets) {
    try {
      Element cpu = child(child(parse(connection.getCapabilities()), "host"), "cpu");
      return cpu == null ? null : hardware(sockets, cpu, expand(connection, cpu));
    } catch (LibvirtException | IllegalStateException e) {
      log.warn("The CPUs of a libvirt host could not be read: {}", e.getMessage());
      return null;
    }
  }

  /**
   * @param cpu the {@code cpu} element of the host's capabilities
   * @param expanded the same CPU with every feature named, or null
   */
  static NodeHardware hardware(int sockets, Element cpu, Element expanded) {
    String vendor = NodeHardware.vendorIn(text(child(cpu, "vendor")));
    TreeSet<String> models = new TreeSet<>(MODELS.getOrDefault(vendor, List.of()));
    String own = text(child(cpu, "model"));
    if (!own.isBlank()) {
      models.add(own);
    }
    List<String> flags = expanded == null ? null : features(expanded);
    return new NodeHardware(sockets, vendor, flags, List.copyOf(models));
  }

  /**
   * The capabilities name a CPU model and what the host has beyond it. Only libvirt knows what the
   * model stands for, and the binding cannot pass the option that makes it say so.
   */
  private static Element expand(Connect connection, Element cpu) {
    String xml =
        "<cpu><arch>x86_64</arch><model>"
            + text(child(cpu, "model"))
            + "</model>"
            + String.join(
                "", features(cpu).stream().map(name -> "<feature name='" + name + "'/>").toList())
            + "</cpu>";
    try {
      Field field = Connect.class.getDeclaredField("vcp");
      field.setAccessible(true);
      CString expanded =
          Libvirt.INSTANCE.virConnectBaselineCPU(
              (ConnectionPointer) field.get(connection), new String[] {xml}, 1, EXPAND_FEATURES);
      return expanded == null ? null : parse(expanded.toString());
    } catch (ReflectiveOperationException | RuntimeException | UnsatisfiedLinkError e) {
      log.warn("The CPU flags of a libvirt host could not be read: {}", e.getMessage());
      return null;
    }
  }

  private static List<String> features(Element cpu) {
    List<String> names = new ArrayList<>();
    for (Element feature : children(cpu, "feature")) {
      names.add(feature.getAttribute("name"));
    }
    return names;
  }

  /** The PCI devices by vendor and product. */
  static List<NodeDevices> devices(Connect connection) throws LibvirtException {
    List<String> descriptions = new ArrayList<>();
    for (String name : connection.listDevices("pci")) {
      try {
        Device device = connection.deviceLookupByName(name);
        descriptions.add(device.getXMLDescription());
        device.free();
      } catch (LibvirtException e) {
        // The device went away after it was listed.
      }
    }
    return devices(descriptions);
  }

  static List<NodeDevices> devices(List<String> descriptions) {
    Map<String, List<String>> addresses = new TreeMap<>();
    Map<String, String> names = new TreeMap<>();
    for (String description : descriptions) {
      Element pci = child(parse(description), "capability");
      if (pci == null || child(pci, "iommuGroup") == null || isPartOfTheBoard(pci)) {
        continue;
      }
      Element vendor = child(pci, "vendor");
      Element product = child(pci, "product");
      if (vendor == null || product == null) {
        continue;
      }
      String source = hex(vendor.getAttribute("id")) + ":" + hex(product.getAttribute("id"));
      addresses
          .computeIfAbsent(source, key -> new ArrayList<>())
          .add(
              address(
                  text(child(pci, "domain")),
                  text(child(pci, "bus")),
                  text(child(pci, "slot")),
                  text(child(pci, "function"))));
      names.put(source, (text(vendor) + " " + text(product)).trim());
    }
    return addresses.entrySet().stream()
        .map(entry -> new NodeDevices(entry.getKey(), names.get(entry.getKey()), entry.getValue()))
        .toList();
  }

  private static boolean isPartOfTheBoard(Element pci) {
    String type = text(child(pci, "class"));
    return BOARD_CLASSES.stream().anyMatch(type::startsWith);
  }

  static List<Guest> guests(Connect connection) throws LibvirtException {
    List<Guest> guests = new ArrayList<>();
    for (int id : connection.listDomains()) {
      add(guests, () -> connection.domainLookupByID(id));
    }
    for (String name : connection.listDefinedDomains()) {
      add(guests, () -> connection.domainLookupByName(name));
    }
    return guests;
  }

  private interface Lookup {
    Domain find() throws LibvirtException;
  }

  private static void add(List<Guest> guests, Lookup lookup) {
    try {
      Domain domain = lookup.find();
      guests.add(guest(domain.getXMLDesc(0)));
      domain.free();
    } catch (LibvirtException e) {
      // The VM went away after it was listed.
    }
  }

  static Guest guest(String domainXml) {
    Element domain = parse(domainXml);
    String name = text(child(domain, "name"));
    List<DeviceUse> uses = new ArrayList<>();
    for (Element device : children(child(domain, "devices"), "hostdev")) {
      Element address = child(child(device, "source"), "address");
      if ("pci".equals(device.getAttribute("type")) && address != null) {
        uses.add(
            new DeviceUse(
                null,
                address(
                    address.getAttribute("domain"),
                    address.getAttribute("bus"),
                    address.getAttribute("slot"),
                    address.getAttribute("function"))));
      }
    }
    return new Guest(name, name, number(text(child(domain, "vcpu"))), memoryMb(domain), uses);
  }

  private static long memoryMb(Element domain) {
    Element memory = child(domain, "memory");
    long amount = number(text(memory));
    return switch (memory == null ? "" : memory.getAttribute("unit")) {
      case "b", "bytes" -> amount / (1024 * 1024);
      case "MiB", "M" -> amount;
      case "GiB", "G" -> amount * 1024;
      default -> amount / 1024;
    };
  }

  /** As Linux writes it: {@code 0000:01:00.0}. */
  private static String address(String domain, String bus, String slot, String function) {
    return "%04x:%02x:%02x.%x"
        .formatted(number(domain), number(bus), number(slot), number(function));
  }

  private static int number(String text) {
    return text.isBlank() ? 0 : Integer.decode(text.trim().replaceFirst("^0+(?=\\d)", ""));
  }

  private static String hex(String id) {
    return id.toLowerCase(java.util.Locale.ROOT).replaceFirst("^0x", "");
  }

  static Element parse(String xml) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      Document document =
          factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
      return document.getDocumentElement();
    } catch (Exception e) {
      throw new IllegalStateException("Libvirt sent XML that cannot be read", e);
    }
  }

  private static Element child(Element parent, String name) {
    List<Element> found = children(parent, name);
    return found.isEmpty() ? null : found.getFirst();
  }

  private static List<Element> children(Element parent, String name) {
    List<Element> found = new ArrayList<>();
    NodeList nodes = parent == null ? null : parent.getChildNodes();
    for (int i = 0; nodes != null && i < nodes.getLength(); i++) {
      Node node = nodes.item(i);
      if (node instanceof Element element && name.equals(element.getTagName())) {
        found.add(element);
      }
    }
    return found;
  }

  private static String text(Element element) {
    return element == null ? "" : element.getTextContent().trim();
  }
}
