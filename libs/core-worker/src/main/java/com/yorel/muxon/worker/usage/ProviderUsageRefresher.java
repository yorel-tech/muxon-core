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
package com.yorel.muxon.worker.usage;

import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.ManagedVm;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.providers.UsbSource;
import com.yorel.muxon.providers.libvirt.LibvirtUsageReader;
import com.yorel.muxon.providers.proxmox.ProxmoxHardwareReader;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskLog;
import com.yorel.muxon.providers.proxmox.ProxmoxUsageReader;
import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeHardware;
import com.yorel.muxon.providers.usage.NodeUsage;
import com.yorel.muxon.spi.work.ExclusiveWork;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Periodically reads usage from every provider and stores it on the node clusters, along with the
 * status of the known nodes. It never adds or removes nodes; inventory sync does that.
 *
 * <p>Hypervisor calls run on their own threads and outside any transaction, so a host that hangs
 * delays neither the command pollers nor the other providers.
 */
@Component
public class ProviderUsageRefresher {

  private static final Logger log = LoggerFactory.getLogger(ProviderUsageRefresher.class);

  /** Kernel updates and administrators change these, but not often. */
  private static final Duration HARDWARE_INTERVAL = Duration.ofHours(1);

  private final ProviderRepository providerRepository;
  private final NodeRepository nodeRepository;
  private final NodeClusterRepository nodeClusterRepository;

  /** How long ago a move can have been that was noticed only now. */
  private static final Duration RECENT_MOVE = Duration.ofHours(1);

  private final PlacementStore placementStore;
  private final VmMoves vmMoves;
  private final TransactionTemplate transaction;
  private final ExclusiveWork work;
  private final long nodeTimeoutSeconds;
  private final ExecutorService executor =
      Executors.newCachedThreadPool(
          Thread.ofPlatform().daemon().name("usage-refresh-", 0).factory());

  /** Ids of the providers and nodes with a read in progress. */
  private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

  /** When a node was last asked for what costs requests of its own. */
  private final Map<UUID, Instant> hardwareRead = new ConcurrentHashMap<>();

  public ProviderUsageRefresher(
      ProviderRepository providerRepository,
      NodeRepository nodeRepository,
      NodeClusterRepository nodeClusterRepository,
      PlacementStore placementStore,
      VmMoves vmMoves,
      PlatformTransactionManager transactionManager,
      ExclusiveWork work,
      @Value("${muxon.provider.usage-node-timeout-seconds:20}") long nodeTimeoutSeconds) {
    this.providerRepository = providerRepository;
    this.nodeRepository = nodeRepository;
    this.nodeClusterRepository = nodeClusterRepository;
    this.placementStore = placementStore;
    this.vmMoves = vmMoves;
    this.transaction = new TransactionTemplate(transactionManager);
    this.work = work;
    this.nodeTimeoutSeconds = nodeTimeoutSeconds;
  }

  @Scheduled(
      initialDelayString = "${muxon.provider.usage-refresh-initial-delay-ms:15000}",
      fixedDelayString = "${muxon.provider.usage-refresh-interval-ms:60000}")
  public void refreshAll() {
    for (ProviderEntity provider : providerRepository.findAll()) {
      if (!inFlight.add(provider.getId())) {
        log.debug("Usage refresh still running for provider {}", provider.getId());
        continue;
      }
      executor.execute(
          () -> {
            try {
              work.runIfFree("usage:" + provider.getId(), () -> refresh(provider));
            } catch (Exception e) {
              log.warn(
                  "Usage refresh failed for provider {}: {}", provider.getId(), e.getMessage());
            } finally {
              inFlight.remove(provider.getId());
            }
          });
    }
  }

  void refresh(ProviderEntity provider) {
    List<NodeEntity> nodes = nodeRepository.findByProviderId(provider.getId());
    if (nodes.isEmpty()) {
      return;
    }
    Instant askedAt = Instant.now();
    Map<UUID, NodeUsage> usage;
    if (provider.getType() == ProviderType.PROXMOX) {
      usage = readProxmox(provider, nodes);
    } else if (provider.getType() == ProviderType.LIBVIRT) {
      usage = readLibvirt(nodes);
    } else {
      return;
    }
    Instant measuredAt = Instant.now();
    List<OutsideMove> moves =
        transaction.execute(status -> store(provider.getId(), usage, askedAt, measuredAt));
    if (provider.getType() == ProviderType.PROXMOX && moves != null) {
      moves.forEach(move -> nameUser(provider, move));
    }
  }

  /**
   * A move that somebody made at the hypervisor.
   *
   * @param fromNode what the hypervisor calls the node that the VM was on, or null
   */
  private record OutsideMove(UUID id, String guestId, String fromNode) {}

  /** The name is nice to have, so nothing depends on it. */
  private void nameUser(ProviderEntity provider, OutsideMove move) {
    try {
      ProxmoxTaskLog.connect(provider.getEndpoint(), provider.getConnectionCredentials())
          .userOfLastMove(move.fromNode(), move.guestId(), Instant.now().minus(RECENT_MOVE))
          .ifPresent(user -> vmMoves.setOutsideUser(move.id(), user));
    } catch (RuntimeException e) {
      log.debug("Nobody knows who moved VM {}: {}", move.guestId(), e.getMessage());
    }
  }

  private Map<UUID, NodeUsage> readProxmox(ProviderEntity provider, List<NodeEntity> nodes) {
    Map<String, NodeUsage> byName =
        ProxmoxUsageReader.connect(provider.getEndpoint(), provider.getConnectionCredentials())
            .read();
    Map<UUID, NodeUsage> usage = new HashMap<>();
    ProxmoxHardwareReader hardware =
        ProxmoxHardwareReader.connect(provider.getEndpoint(), provider.getConnectionCredentials());
    Optional<Map<String, List<NodeDevices>>> devices = hardware.mappedDevices();
    Map<String, List<NodeDevices>> usb =
        hardware.mappedUsbDevices(
            nodes.stream()
                .map(NodeEntity::getExternalId)
                .filter(name -> byName.containsKey(name) && byName.get(name).online())
                .toList());
    GuestsOnNodes guests = new GuestsOnNodes(placementStore.managedVms(provider.getId()));
    for (NodeEntity node : nodes) {
      NodeUsage reading = byName.get(node.getExternalId());
      if (reading == null) {
        continue;
      }
      if (reading.online()) {
        boolean due = node.getCpuSockets() == null || isHardwareDue(node.getId());
        if (due) {
          reading = reading.withHardware(hardware.read(node.getExternalId()).orElse(null));
          hardwareRead.put(node.getId(), Instant.now());
        }
        if (devices.isPresent()) {
          List<NodeDevices> found =
              new ArrayList<>(devices.get().getOrDefault(node.getExternalId(), List.of()));
          List<NodeDevices> foundUsb = usb.get(node.getExternalId());
          found.addAll(foundUsb != null ? foundUsb : lastKnownUsb(node));
          reading = reading.withDevices(found);
          if (!found.isEmpty() && (due || hasNew(found, node.getDevices()))) {
            reading = withGuestDevices(reading, node, guests, hardware);
          }
        }
      }
      usage.put(node.getId(), reading);
    }
    return usage;
  }

  private boolean isHardwareDue(UUID nodeId) {
    Instant last = hardwareRead.get(nodeId);
    return last == null || last.isBefore(Instant.now().minus(HARDWARE_INTERVAL));
  }

  private static List<NodeDevices> lastKnownUsb(NodeEntity node) {
    return node.getDevices() == null
        ? List.of()
        : node.getDevices().stream().filter(found -> UsbSource.isUsb(found.source())).toList();
  }

  private static boolean hasNew(List<NodeDevices> found, List<NodeDevices> before) {
    Set<String> known =
        before == null
            ? Set.of()
            : before.stream().map(NodeDevices::source).collect(Collectors.toSet());
    return found.stream().anyMatch(devices -> !known.contains(devices.source()));
  }

  /** One request for each guest that can have a device which Muxon does not know about. */
  private static NodeUsage withGuestDevices(
      NodeUsage reading, NodeEntity node, GuestsOnNodes guests, ProxmoxHardwareReader hardware) {
    return reading.withGuests(
        reading.guests().stream()
            .map(
                guest ->
                    guest.devices() != null || !guests.mayHaveOwnDevices(guest)
                        ? guest
                        : new Guest(
                            guest.id(),
                            guest.name(),
                            guest.cpus(),
                            guest.memoryMb(),
                            hardware.devicesOf(node.getExternalId(), guest.id()).orElse(null)))
            .toList());
  }

  private Map<UUID, NodeUsage> readLibvirt(List<NodeEntity> nodes) {
    Map<UUID, Future<NodeUsage>> pending = new HashMap<>();
    Map<UUID, NodeUsage> usage = new HashMap<>();
    for (NodeEntity node : nodes) {
      // A native libvirt call cannot be interrupted, so do not stack up threads on a hung host.
      if (!inFlight.add(node.getId())) {
        usage.put(node.getId(), NodeUsage.offline());
        continue;
      }
      pending.put(
          node.getId(),
          executor.submit(
              () -> {
                try {
                  return LibvirtUsageReader.read(node);
                } finally {
                  inFlight.remove(node.getId());
                }
              }));
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(nodeTimeoutSeconds);
    pending.forEach((id, future) -> usage.put(id, await(id, future, deadline)));
    return usage;
  }

  private static NodeUsage await(UUID nodeId, Future<NodeUsage> future, long deadline) {
    try {
      return future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (ExecutionException e) {
      log.warn("Libvirt node {} could not be read: {}", nodeId, e.getCause().getMessage());
    } catch (TimeoutException e) {
      log.warn("Libvirt node {} did not answer in time", nodeId);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while reading libvirt nodes", e);
    }
    return NodeUsage.offline();
  }

  private List<OutsideMove> store(
      UUID providerId, Map<UUID, NodeUsage> usage, Instant askedAt, Instant measuredAt) {
    List<OutsideMove> moves = new ArrayList<>();
    Map<UUID, List<NodeUsage>> byCluster = new HashMap<>();
    GuestsOnNodes guests = new GuestsOnNodes(placementStore.managedVms(providerId));
    // Load the rows again: they may have changed or gone while the provider was being read.
    for (NodeEntity node : nodeRepository.findByProviderId(providerId)) {
      NodeUsage reading = usage.get(node.getId());
      if (reading == null) {
        continue;
      }
      if (reading.online()) {
        node.setLastSeenAt(measuredAt);
        storeFacts(node, reading, guests);
        moves.addAll(followMovedVms(node, reading, guests, askedAt));
      }
      if (node.getStatus() != Node.StatusEnum.MAINTENANCE) {
        node.setStatus(reading.online() ? Node.StatusEnum.READY : Node.StatusEnum.DOWN);
      }
      nodeRepository.save(node);
      if (node.getCluster() != null) {
        byCluster.computeIfAbsent(node.getCluster().getId(), key -> new ArrayList<>()).add(reading);
      }
    }
    byCluster.forEach(
        (clusterId, readings) ->
            nodeClusterRepository
                .findById(clusterId)
                .ifPresent(
                    cluster -> {
                      cluster.setResources(UsageAggregator.sum(readings, measuredAt));
                      nodeClusterRepository.save(cluster);
                    }));
    return moves;
  }

  /** What a reading does not say stays as it was. */
  private static void storeFacts(NodeEntity node, NodeUsage reading, GuestsOnNodes guests) {
    NodeHardware hardware = reading.hardware();
    if (hardware != null) {
      if (hardware.cpuSockets() > 0) {
        node.setCpuSockets(hardware.cpuSockets());
      }
      if (hardware.cpuFlags() != null) {
        node.setCpuVendor(hardware.cpuVendor());
        node.setCpuFlags(hardware.cpuFlags());
      }
      if (!hardware.cpuModels().isEmpty()) {
        node.setCpuModels(hardware.cpuModels());
      }
    }
    if (reading.storageNames() != null) {
      node.setStorages(reading.storageNames().stream().distinct().sorted().toList());
    }
    if (reading.devices() != null) {
      node.setDevices(guests.withUse(node, reading));
    }
    guests.count(node, reading);
  }

  private List<OutsideMove> followMovedVms(
      NodeEntity node, NodeUsage reading, GuestsOnNodes guests, Instant askedAt) {
    List<OutsideMove> moves = new ArrayList<>();
    if (reading.guests() == null) {
      return moves;
    }
    for (Guest guest : reading.guests()) {
      ManagedVm vm = guests.managed(guest);
      if (vm != null && !node.getId().equals(vm.nodeId())) {
        log.debug("VM {} is on node {} now", vm.id(), node.getName());
        if (placementStore.moved(vm, node.getId(), askedAt) && vm.nodeId() != null) {
          moves.add(
              new OutsideMove(
                  vmMoves.addOutside(vm.id(), vm.nodeId(), node.getId()),
                  guest.id(),
                  nodeRepository
                      .findById(vm.nodeId())
                      .map(NodeEntity::getExternalId)
                      .orElse(null)));
        }
      }
    }
    return moves;
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
  }
}
