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

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Changes to a domain's XML and the XML of its snapshots. */
final class LibvirtDomainEdits {

  private static final Pattern MEMORY = Pattern.compile("<memory(\\s[^>]*)?>\\d+</memory>");
  private static final Pattern CURRENT_MEMORY =
      Pattern.compile("<currentMemory(\\s[^>]*)?>\\d+</currentMemory>");
  private static final Pattern VCPU = Pattern.compile("<vcpu(\\s[^>]*)?>\\d+</vcpu>");
  private static final Pattern CPU_TUNE = Pattern.compile("<cputune>");
  private static final Pattern SHARES = Pattern.compile("<shares>\\d+</shares>\\s*");
  private static final Pattern EMPTY_CPU_TUNE = Pattern.compile("<cputune>\\s*</cputune>\\s*");
  private static final Pattern DISK =
      Pattern.compile("<disk\\s[^>]*device=['\"]disk['\"].*?</disk>", Pattern.DOTALL);
  private static final Pattern SOURCE_FILE = Pattern.compile("<source\\s[^>]*file=['\"]([^'\"]+)");
  private static final Pattern TARGET_DEV = Pattern.compile("<target\\s[^>]*dev=['\"]([^'\"]+)");

  private LibvirtDomainEdits() {}

  /** The XML with the new CPU count and memory. Null keeps the current value. */
  static String withSize(String domainXml, Integer cpus, Integer memoryMb) {
    String xml = domainXml;
    if (memoryMb != null) {
      long kib = memoryMb * 1024L;
      xml = replace(xml, MEMORY, "<memory unit='KiB'>" + kib + "</memory>", "memory");
      xml =
          CURRENT_MEMORY
              .matcher(xml)
              .replaceFirst("<currentMemory unit='KiB'>" + kib + "</currentMemory>");
    }
    if (cpus != null) {
      xml = replace(xml, VCPU, "<vcpu placement='static'>" + cpus + "</vcpu>", "vcpu");
    }
    return xml;
  }

  /** The XML with this share of the CPU time. Null takes the domain's own share away. */
  static String withCpuWeight(String domainXml, Integer weight) {
    String xml = EMPTY_CPU_TUNE.matcher(SHARES.matcher(domainXml).replaceAll("")).replaceAll("");
    if (weight == null) {
      return xml;
    }
    String shares = "<shares>" + weight + "</shares>";
    Matcher tune = CPU_TUNE.matcher(xml);
    if (tune.find()) {
      return xml.substring(0, tune.end()) + shares + xml.substring(tune.end());
    }
    Matcher vcpu = VCPU.matcher(xml);
    if (!vcpu.find()) {
      throw new IllegalStateException("The domain has no vcpu element");
    }
    return xml.substring(0, vcpu.end())
        + "<cputune>"
        + shares
        + "</cputune>"
        + xml.substring(vcpu.end());
  }

  private static String replace(String xml, Pattern pattern, String with, String element) {
    Matcher matcher = pattern.matcher(xml);
    if (!matcher.find()) {
      throw new IllegalStateException("The domain has no " + element + " element");
    }
    return matcher.replaceFirst(Matcher.quoteReplacement(with));
  }

  /** The file behind the disk with this target device, such as {@code vdb}. */
  static String diskFile(String domainXml, String device) {
    Matcher disks = DISK.matcher(domainXml);
    while (disks.find()) {
      Matcher target = TARGET_DEV.matcher(disks.group());
      Matcher source = SOURCE_FILE.matcher(disks.group());
      if (target.find() && target.group(1).equals(device) && source.find()) {
        return source.group(1);
      }
    }
    throw new IllegalStateException("The domain has no disk " + device);
  }

  static String snapshotXml(String name, String description) {
    return "<domainsnapshot><name>"
        + escape(name)
        + "</name><description>"
        + escape(description == null ? "" : description)
        + "</description></domainsnapshot>";
  }

  private static String escape(String text) {
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }
}
