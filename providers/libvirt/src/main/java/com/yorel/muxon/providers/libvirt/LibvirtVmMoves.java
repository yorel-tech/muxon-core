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

import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.libvirt.LibvirtMoveHost.DomainView;
import com.yorel.muxon.providers.libvirt.LibvirtMoveHost.PoolView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.libvirt.Domain.MigrateFlags;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Moves VMs between libvirt hosts, and says beforehand what is against it. Libvirt checks less than
 * Proxmox does, so what it would get wrong is refused here.
 */
final class LibvirtVmMoves {

  private static final Logger logger = LoggerFactory.getLogger(LibvirtVmMoves.class);

  /** Pools that every host sees the same content in. Any other counts as local. */
  private static final Set<String> SHARED_POOLS =
      Set.of("netfs", "iscsi", "iscsi-direct", "rbd", "sheepdog", "gluster", "vstorage");

  /** Opens the connection to a node. */
  interface Hosts {
    LibvirtMoveHost open(UUID nodeId) throws LibvirtException;
  }

  private final Hosts hosts;
  private final Duration pollInterval;

  LibvirtVmMoves(Hosts hosts, Duration pollInterval) {
    this.hosts = hosts;
    this.pollInterval = pollInterval;
  }

  // Check

  /** A disk of the VM, and the pool it is in, if that is known. */
  private record Disk(String path, PoolView pool) {
    boolean shared() {
      return pool != null && SHARED_POOLS.contains(pool.type());
    }
  }

  /**
   * @param from the node that the VM is on
   */
  VmMoveCheck check(UUID vmId, UUID from, List<VmMoveNode> targets) throws LibvirtException {
    LibvirtMoveHost host = hosts.open(from);
    DomainView vm =
        host.domain(vmId)
            .orElseThrow(() -> new IllegalStateException("The VM is not on its server"));
    List<String> always = new ArrayList<>();
    List<String> whileRunning = new ArrayList<>();
    List<String> whileStopped = new ArrayList<>();
    if (vm.snapshots() > 0) {
      always.add("It has snapshots. Libvirt cannot move them, so delete them first.");
    }
    List<Disk> disks = disks(host, vm.xml());
    for (String cdrom : LibvirtDeviceXml.sourceFiles(vm.xml(), "cdrom")) {
      if (!new Disk(cdrom, host.poolOfVolume(cdrom).orElse(null)).shared()) {
        always.add("An ISO on storage of its server is attached. Detach it first.");
        break;
      }
    }
    List<Disk> local = disks.stream().filter(disk -> !disk.shared()).toList();
    if (local.stream().anyMatch(disk -> disk.pool() == null)) {
      always.add("A disk is in no storage pool, so nothing is known about it.");
    }
    if (!local.isEmpty()) {
      whileStopped.add(
          "Its disks are on local storage, which libvirt only copies while the VM runs. Start it,"
              + " or use shared storage.");
    }
    if (!LibvirtDeviceXml.hostDevicesIn(vm.xml()).isEmpty()) {
      whileRunning.add("It has devices of its server. Stop it first.");
    }
    long bytes = 0;
    for (Disk disk : local) {
      bytes += host.capacity(disk.path());
    }
    Map<UUID, List<String>> byNode = new HashMap<>();
    for (VmMoveNode target : targets) {
      List<String> against = against(host, target, vm, disks);
      if (!against.isEmpty()) {
        byNode.put(target.id(), against);
      }
    }
    List<String> now = new ArrayList<>(always);
    now.addAll(vm.active() ? whileRunning : whileStopped);
    List<String> stopped = new ArrayList<>(always);
    stopped.addAll(whileStopped);
    return new VmMoveCheck(vm.active(), now, stopped, byNode, bytes);
  }

  private List<String> against(
      LibvirtMoveHost from, VmMoveNode target, DomainView vm, List<Disk> disks) {
    List<String> against = new ArrayList<>();
    try {
      LibvirtMoveHost host = hosts.open(target.id());
      if (host.domain(UUID.fromString(LibvirtDeviceXml.uuid(vm.xml()))).isPresent()) {
        against.add("it has a VM with the same ID");
      }
      Map<String, PoolView> pools = new LinkedHashMap<>();
      disks.stream()
          .filter(disk -> disk.pool() != null)
          .forEach(disk -> pools.put(disk.pool().name(), disk.pool()));
      for (PoolView pool : pools.values()) {
        Optional<PoolView> there = host.pool(pool.name());
        if (there.filter(PoolView::active).isEmpty()) {
          against.add("no storage " + pool.name());
        } else if (!String.valueOf(pool.targetPath()).equals(there.get().targetPath())) {
          against.add("the storage " + pool.name() + " is at another path");
        }
      }
      for (Disk disk : disks) {
        // A local pool may be a shared folder that libvirt knows nothing about. Copying a disk
        // over itself would destroy it.
        if (!disk.shared()
            && disk.pool() != null
            && host.hasVolume(disk.pool().name(), disk.path())) {
          against.add("it already has a file " + disk.path());
        }
      }
      for (String network : LibvirtDeviceXml.networks(vm.xml())) {
        if (host.networkXml(network).isEmpty() && from.networkXml(network).isEmpty()) {
          against.add("no network " + network);
        }
      }
    } catch (LibvirtException | RuntimeException e) {
      against.add("it did not answer: " + e.getMessage());
    }
    return against;
  }

  private static List<Disk> disks(LibvirtMoveHost host, String xml) throws LibvirtException {
    List<Disk> disks = new ArrayList<>();
    for (String path : LibvirtDeviceXml.sourceFiles(xml, "disk")) {
      disks.add(new Disk(path, host.poolOfVolume(path).orElse(null)));
    }
    return disks;
  }

  // Move

  VmMoveResult move(VmMoveRequest request) throws LibvirtException {
    UUID from = request.fromNodeId();
    if (request.resumed()) {
      // The worker that began it is gone, and libvirt has stopped the move with it.
      return whereItIs(from, request, "The move was interrupted. Try again.");
    }
    UUID vmId = request.vmId();
    LibvirtMoveHost host = hosts.open(from);
    LibvirtMoveHost target = hosts.open(request.targetNodeId());
    DomainView vm =
        host.domain(vmId)
            .orElseThrow(() -> new IllegalStateException("The VM is not on its server"));
    // Before anything moves, because a USB device may have been unplugged.
    List<String> devices = target.hostDevices(request.devices());
    for (String network : LibvirtDeviceXml.networks(vm.xml())) {
      if (target.networkXml(network).isEmpty()) {
        target.createNetwork(
            host.networkXml(network)
                .orElseThrow(() -> new IllegalStateException("There is no network " + network)));
      }
    }
    boolean copiesDisks = disks(host, vm.xml()).stream().anyMatch(disk -> !disk.shared());
    CompletableFuture<Void> migration = new CompletableFuture<>();
    Thread.ofPlatform()
        .daemon()
        .name("vm-move-" + vmId)
        .start(
            () -> {
              try {
                host.migrate(vmId, target, flags(vm.active(), copiesDisks));
                migration.complete(null);
              } catch (LibvirtException | RuntimeException | Error e) {
                migration.completeExceptionally(e);
              }
            });
    String stopped = follow(host, migration, request);
    String error = null;
    try {
      migration.join();
    } catch (RuntimeException e) {
      error = String.valueOf((e.getCause() == null ? e : e.getCause()).getMessage());
    }
    VmMoveResult result = whereItIs(from, request, stopped == null ? error : stopped);
    if (result.outcome() == VmMoveResult.Outcome.MOVED && !devices.isEmpty()) {
      DomainView moved = target.domain(vmId).orElseThrow();
      target.define(LibvirtDeviceXml.withHostDevices(moved.xml(), devices));
    }
    return CANCELLED.equals(result.error()) ? VmMoveResult.cancelled(result.nodeId()) : result;
  }

  private static final String CANCELLED = "cancelled";

  /** Never UNSAFE: when libvirt has doubts, the VM stays. */
  static long flags(boolean running, boolean copiesDisks) {
    long flags = MigrateFlags.PERSIST_DEST | MigrateFlags.UNDEFINE_SOURCE;
    if (!running) {
      return flags | MigrateFlags.OFFLINE;
    }
    flags |= MigrateFlags.LIVE | MigrateFlags.AUTO_CONVERGE;
    return copiesDisks ? flags | MigrateFlags.NON_SHARED_DISK : flags;
  }

  /**
   * @return why the move was stopped, or null
   */
  private String follow(
      LibvirtMoveHost host, CompletableFuture<Void> migration, VmMoveRequest request) {
    long deadline = System.nanoTime() + request.timeout().toNanos();
    String stopped = null;
    while (true) {
      try {
        migration.get(pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        return stopped;
      } catch (ExecutionException e) {
        return stopped;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while the VM was being moved", e);
      } catch (TimeoutException e) {
        // Still running.
      }
      if (stopped == null) {
        if (request.watcher().isCancelled()) {
          stopped = CANCELLED;
        } else if (System.nanoTime() >= deadline) {
          stopped =
              "The move took longer than "
                  + request.timeout().toMinutes()
                  + " minutes and was stopped";
        }
      }
      try {
        if (stopped != null) {
          host.abort(request.vmId());
        } else {
          host.progress(request.vmId()).ifPresent(request.watcher()::progress);
        }
      } catch (LibvirtException e) {
        logger.debug("VM {} while it is moved: {}", request.vmId(), e.getMessage());
      }
    }
  }

  /** Looks at both hosts. A VM that runs on both, or is on none, needs an administrator. */
  private VmMoveResult whereItIs(UUID from, VmMoveRequest request, String error) {
    Optional<DomainView> before;
    Optional<DomainView> after;
    try {
      before = hosts.open(from).domain(request.vmId());
      after = hosts.open(request.targetNodeId()).domain(request.vmId());
    } catch (LibvirtException | RuntimeException e) {
      return VmMoveResult.failed(
          null,
          (error == null ? "" : error + ". ")
              + "It is not known where the VM is, because a server did not answer: "
              + e.getMessage());
    }
    boolean runsBefore = before.filter(DomainView::active).isPresent();
    boolean runsAfter = after.filter(DomainView::active).isPresent();
    if (before.isEmpty() && after.isEmpty()) {
      return VmMoveResult.failed(null, "The VM is on neither server. An administrator has to look");
    }
    if (runsBefore && runsAfter) {
      return VmMoveResult.failed(null, "The VM runs on both servers. An administrator has to look");
    }
    if (after.isPresent() && (before.isEmpty() || runsAfter)) {
      return VmMoveResult.moved(request.targetNodeId());
    }
    return VmMoveResult.failed(from, error == null ? "The VM was not moved" : error);
  }
}
