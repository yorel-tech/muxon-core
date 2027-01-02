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
import org.libvirt.LibvirtException;

/** What moving a VM needs of one libvirt host. */
interface LibvirtMoveHost {

  /**
   * A domain that is defined on the host.
   *
   * @param active whether it runs or is paused
   * @param xml as it is stored
   */
  record DomainView(boolean active, int snapshots, String xml) {}

  /**
   * @param type such as dir, netfs or logical
   */
  record PoolView(String name, String type, boolean active, String targetPath) {}

  /** The domain with this UUID, or nothing when the host has none. */
  Optional<DomainView> domain(UUID vmId) throws LibvirtException;

  /** The pool that a disk file is in. */
  Optional<PoolView> poolOfVolume(String path) throws LibvirtException;

  Optional<PoolView> pool(String name) throws LibvirtException;

  /** Whether a pool of the host has a file with this path, looked up anew. */
  boolean hasVolume(String pool, String path) throws LibvirtException;

  /** The size of a disk file as its guest sees it. */
  long capacity(String path) throws LibvirtException;

  Optional<String> networkXml(String name) throws LibvirtException;

  /** Defines a network, starts it, and has it start with the host. */
  void createNetwork(String xml) throws LibvirtException;

  /** Blocks until the move has ended. */
  void migrate(UUID vmId, LibvirtMoveHost target, long flags) throws LibvirtException;

  /** How much of the running move is done, in percent. */
  Optional<Integer> progress(UUID vmId) throws LibvirtException;

  /** Stops the running move. */
  void abort(UUID vmId) throws LibvirtException;

  void define(String domainXml) throws LibvirtException;

  /**
   * The elements for devices of this host.
   *
   * @throws IllegalStateException when one of them is not there
   */
  List<String> hostDevices(List<AttachedDevice> devices) throws LibvirtException;
}
