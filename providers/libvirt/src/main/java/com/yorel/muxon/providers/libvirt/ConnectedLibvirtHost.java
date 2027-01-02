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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.DomainJobInfo;
import org.libvirt.LibvirtException;
import org.libvirt.Network;
import org.libvirt.StoragePool;

/** A libvirt host behind a connection. */
final class ConnectedLibvirtHost implements LibvirtMoveHost {

  /** The stored definition, which also holds while the domain runs. */
  private static final int STORED = 2;

  private static final Pattern POOL_TYPE = Pattern.compile("<pool\\s[^>]*type=['\"]([^'\"]+)");
  private static final Pattern PATH = Pattern.compile("(?s)<target>.*?<path>([^<]+)</path>");

  private final Connect connection;

  ConnectedLibvirtHost(Connect connection) {
    this.connection = connection;
  }

  @Override
  public Optional<DomainView> domain(UUID vmId) throws LibvirtException {
    for (String id : connection.listDefinedDomains()) {
      Domain domain = connection.domainLookupByName(id);
      if (domain != null && vmId.toString().equals(domain.getUUIDString())) {
        return Optional.of(new DomainView(false, domain.snapshotNum(), domain.getXMLDesc(STORED)));
      }
    }
    for (int id : connection.listDomains()) {
      Domain domain = connection.domainLookupByID(id);
      if (domain != null && vmId.toString().equals(domain.getUUIDString())) {
        return Optional.of(new DomainView(true, domain.snapshotNum(), domain.getXMLDesc(STORED)));
      }
    }
    return Optional.empty();
  }

  private Domain lookup(UUID vmId) throws LibvirtException {
    return connection.domainLookupByUUIDString(vmId.toString());
  }

  @Override
  public Optional<PoolView> poolOfVolume(String path) throws LibvirtException {
    for (String name : connection.listStoragePools()) {
      StoragePool pool = connection.storagePoolLookupByName(name);
      PoolView view = view(pool);
      if (view.targetPath() != null && path.startsWith(view.targetPath() + "/")) {
        return Optional.of(view);
      }
    }
    return Optional.empty();
  }

  @Override
  public Optional<PoolView> pool(String name) throws LibvirtException {
    for (String active : connection.listStoragePools()) {
      if (active.equals(name)) {
        return Optional.of(view(connection.storagePoolLookupByName(name)));
      }
    }
    return Optional.empty();
  }

  private static PoolView view(StoragePool pool) throws LibvirtException {
    String xml = pool.getXMLDesc(0);
    return new PoolView(
        pool.getName(),
        first(POOL_TYPE, xml),
        pool.isActive() == 1,
        LibvirtDeviceXml.unescape(first(PATH, xml)));
  }

  private static String first(Pattern pattern, String xml) {
    Matcher matcher = pattern.matcher(xml);
    return matcher.find() ? matcher.group(1) : null;
  }

  @Override
  public boolean hasVolume(String pool, String path) throws LibvirtException {
    if (pool(pool).isEmpty()) {
      return false;
    }
    StoragePool found = connection.storagePoolLookupByName(pool);
    found.refresh(0);
    for (String volume : found.listVolumes()) {
      if (path.equals(found.storageVolLookupByName(volume).getPath())) {
        return true;
      }
    }
    return false;
  }

  @Override
  public long capacity(String path) throws LibvirtException {
    return connection.storageVolLookupByPath(path).getInfo().capacity;
  }

  @Override
  public Optional<String> networkXml(String name) throws LibvirtException {
    for (String active : connection.listNetworks()) {
      if (active.equals(name)) {
        return Optional.of(connection.networkLookupByName(name).getXMLDesc(0));
      }
    }
    return Optional.empty();
  }

  @Override
  public void createNetwork(String xml) throws LibvirtException {
    Network network = connection.networkDefineXML(xml);
    if (network.isActive() != 1) {
      network.create();
    }
    network.setAutostart(true);
  }

  @Override
  public void migrate(UUID vmId, LibvirtMoveHost target, long flags) throws LibvirtException {
    lookup(vmId).migrate(((ConnectedLibvirtHost) target).connection, flags, null, null, 0);
  }

  @Override
  public Optional<Integer> progress(UUID vmId) throws LibvirtException {
    DomainJobInfo job = lookup(vmId).getJobInfo();
    return job.getDataTotal() <= 0
        ? Optional.empty()
        : Optional.of((int) Math.min(99, 100 * job.getDataProcessed() / job.getDataTotal()));
  }

  @Override
  public void abort(UUID vmId) throws LibvirtException {
    lookup(vmId).abortJob();
  }

  @Override
  public void define(String domainXml) throws LibvirtException {
    connection.domainDefineXML(domainXml);
  }

  @Override
  public List<String> hostDevices(List<AttachedDevice> devices) throws LibvirtException {
    return LibvirtDeviceXml.hostDevices(connection, devices);
  }
}
