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

import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.providers.usage.NodeUsage;
import com.yorel.muxon.providers.usage.StorageUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.DomainInfo;
import org.libvirt.LibvirtException;
import org.libvirt.NodeInfo;
import org.libvirt.StoragePool;
import org.libvirt.StoragePoolInfo;

/**
 * Reads usage of one libvirt host. The Java binding has no host CPU or page-cache statistics, so
 * CPU and memory are what the running VMs use, without the host's own overhead.
 */
public final class LibvirtUsageReader {

  private static final long CPU_SAMPLE_MILLIS = 1000;
  private static final Pattern POOL_TYPE = Pattern.compile("<pool\\s+type=['\"]([^'\"]+)");
  private static final Pattern POOL_SOURCE = Pattern.compile("(?s)<source>(.*?)</source>");
  private static final Set<String> NETWORK_POOL_TYPES =
      Set.of("netfs", "rbd", "gluster", "iscsi", "iscsi-direct");

  private LibvirtUsageReader() {}

  /**
   * Reads the node, blocking for about a second to sample CPU time.
   *
   * @throws IllegalStateException if libvirt cannot be reached or queried
   */
  public static NodeUsage read(NodeEntity node) throws InterruptedException {
    Map<String, String> credentials =
        node.getCredentials() != null ? node.getCredentials() : Map.of();
    LibvirtConnectionManager connections =
        new LibvirtConnectionManager(
            LibvirtNodeInventorySupport.connectionUriForNode(node), credentials);
    try {
      return read(connections.getConnection(), String.valueOf(node.getId()));
    } catch (LibvirtException e) {
      throw new IllegalStateException(e.getMessage(), e);
    } finally {
      connections.closeAll();
    }
  }

  private static NodeUsage read(Connect connection, String nodeKey)
      throws LibvirtException, InterruptedException {
    NodeInfo info = connection.nodeInfo();
    int cpus = info.maxCpus() > 0 ? info.maxCpus() : info.cpus;

    long startedAt = System.nanoTime();
    Map<Integer, DomainInfo> before = runningDomains(connection);
    Thread.sleep(CPU_SAMPLE_MILLIS);
    Map<Integer, DomainInfo> after = runningDomains(connection);
    long elapsedNanos = System.nanoTime() - startedAt;

    long cpuNanos = 0;
    long memoryKib = 0;
    for (Map.Entry<Integer, DomainInfo> entry : after.entrySet()) {
      memoryKib += entry.getValue().memory;
      DomainInfo earlier = before.get(entry.getKey());
      if (earlier != null) {
        cpuNanos += Math.max(0, entry.getValue().cpuTime - earlier.cpuTime);
      }
    }
    List<StorageUsage> pools = new ArrayList<>();
    List<String> poolNames = new ArrayList<>();
    readPools(connection, nodeKey, pools, poolNames);
    List<LibvirtUsb> usb = LibvirtHardware.usb(connection);
    return new NodeUsage(
        true,
        cpus,
        Math.min(cpus, (double) cpuNanos / elapsedNanos),
        info.memory * 1024,
        memoryKib * 1024,
        pools,
        poolNames,
        LibvirtHardware.guests(connection, usb),
        LibvirtHardware.read(connection, LibvirtNodeInventorySupport.sockets(info)),
        LibvirtHardware.devices(connection, usb));
  }

  private static Map<Integer, DomainInfo> runningDomains(Connect connection)
      throws LibvirtException {
    Map<Integer, DomainInfo> domains = new HashMap<>();
    for (int id : connection.listDomains()) {
      try {
        Domain domain = connection.domainLookupByID(id);
        try {
          domains.put(id, domain.getInfo());
        } finally {
          domain.free();
        }
      } catch (LibvirtException e) {
        // The VM stopped after it was listed.
      }
    }
    return domains;
  }

  private static void readPools(
      Connect connection, String nodeKey, List<StorageUsage> pools, List<String> names)
      throws LibvirtException {
    // The driver starts the pool "default" when it is off, so the ones that are off count as well.
    names.addAll(List.of(connection.listDefinedStoragePools()));
    Set<String> directoryFilesystems = new HashSet<>();
    for (String name : connection.listStoragePools()) {
      names.add(name);
      try {
        StoragePool pool = connection.storagePoolLookupByName(name);
        try {
          String xml = pool.getXMLDesc(0);
          StoragePoolInfo info = pool.getInfo();
          // Directory pools report the filesystem they are on, so two pools on one filesystem
          // would otherwise be counted twice.
          if ("dir".equals(poolType(xml))
              && !directoryFilesystems.add(info.capacity + "/" + info.available)) {
            continue;
          }
          pools.add(toUsage(nodeKey, name, xml, info.capacity, info.available));
        } finally {
          pool.free();
        }
      } catch (LibvirtException e) {
        // The pool was stopped after it was listed.
      }
    }
  }

  static StorageUsage toUsage(
      String nodeKey, String poolName, String xml, long capacity, long available) {
    Matcher source = POOL_SOURCE.matcher(xml);
    boolean shared = NETWORK_POOL_TYPES.contains(poolType(xml)) && source.find();
    String key =
        shared ? poolType(xml) + source.group(1).replaceAll("\\s+", "") : nodeKey + "/" + poolName;
    return new StorageUsage(key, shared, capacity, Math.max(0, capacity - available));
  }

  private static String poolType(String xml) {
    Matcher type = POOL_TYPE.matcher(xml);
    return type.find() ? type.group(1) : "";
  }
}
