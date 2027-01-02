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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.Resources;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.ManagedVm;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class ProviderUsageRefresherTest {

  private static final long GIB = 1024L * 1024L * 1024L;

  private final NodeRepository nodes = mock(NodeRepository.class);
  private final NodeClusterRepository clusters = mock(NodeClusterRepository.class);
  private final PlacementStore placements = mock(PlacementStore.class);
  private final VmMoves moves = mock(VmMoves.class);
  private final ProviderUsageRefresher refresher =
      new ProviderUsageRefresher(
          mock(ProviderRepository.class),
          nodes,
          clusters,
          placements,
          moves,
          mock(PlatformTransactionManager.class),
          ExclusiveWork.withinProcess(),
          5);
  private final ProviderEntity provider = new ProviderEntity();
  private final NodeClusterEntity cluster = new NodeClusterEntity("lab");
  private HttpServer pve;
  private int responseStatus = 200;
  private String responseBody;
  private volatile int socketRequests;

  @BeforeEach
  void setUp() throws Exception {
    pve = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    pve.createContext(
        "/api2/json/cluster/resources",
        exchange -> {
          byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(responseStatus, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    pve.createContext(
        "/api2/json/nodes/pve1/status",
        exchange -> {
          socketRequests++;
          byte[] body = "{\"data\":{\"cpuinfo\":{\"sockets\":2}}}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    pve.start();
    provider.setId(UUID.randomUUID());
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint("http://127.0.0.1:" + pve.getAddress().getPort());
    provider.setCredentials(Map.of("apiToken", "t"));
    cluster.setId(UUID.randomUUID());
    when(clusters.findById(cluster.getId())).thenReturn(Optional.of(cluster));
  }

  @AfterEach
  void tearDown() {
    pve.stop(0);
    refresher.shutdown();
  }

  private NodeEntity node(String name, Node.StatusEnum status) {
    NodeEntity node = new NodeEntity(name);
    node.setId(UUID.randomUUID());
    node.setExternalId(name);
    node.setCluster(cluster);
    node.setStatus(status);
    return node;
  }

  @Test
  void storesNodeStatusAndClusterUsageAndCountsSharedStorageOnce() {
    NodeEntity first = node("pve1", Node.StatusEnum.UNKNOWN);
    NodeEntity second = node("pve2", Node.StatusEnum.MAINTENANCE);
    NodeEntity third = node("pve3", Node.StatusEnum.READY);
    when(nodes.findByProviderId(provider.getId())).thenReturn(List.of(first, second, third));
    responseBody =
        """
        {"data":[
          {"type":"node","node":"pve1","status":"online","cpu":0.5,"maxcpu":8,
           "mem":%1$d,"maxmem":%2$d},
          {"type":"node","node":"pve2","status":"online","cpu":0.05,"maxcpu":8,
           "mem":%1$d,"maxmem":%2$d},
          {"type":"node","node":"pve3","status":"offline"},
          {"type":"storage","node":"pve1","storage":"local","disk":%1$d,"maxdisk":%2$d},
          {"type":"storage","node":"pve2","storage":"local","disk":%1$d,"maxdisk":%2$d},
          {"type":"storage","node":"pve1","storage":"nfs","shared":1,"disk":%1$d,"maxdisk":%2$d},
          {"type":"storage","node":"pve2","storage":"nfs","shared":1,"disk":%1$d,"maxdisk":%2$d}
        ]}
        """
            .formatted(4 * GIB, 16 * GIB);

    refresher.refresh(provider);

    assertEquals(Node.StatusEnum.READY, first.getStatus());
    assertEquals(Node.StatusEnum.MAINTENANCE, second.getStatus());
    assertEquals(Node.StatusEnum.DOWN, third.getStatus());
    assertNotNull(first.getLastSeenAt());
    assertNull(third.getLastSeenAt());
    assertNull(first.getResources());

    Resources total = cluster.getResources();
    assertEquals(16, total.getCpu().getTotal());
    assertEquals(12, total.getCpu().getAvailable());
    assertEquals(27.5, total.getCpu().getUsedPercent());
    assertEquals(32 * 1024, total.getMemory().getTotalMb());
    assertEquals(24 * 1024, total.getMemory().getAvailableMb());
    assertEquals(48, total.getStorage().getTotalGb());
    assertEquals(36, total.getStorage().getAvailableGb());
    assertNotNull(total.getMeasuredAt());
  }

  @Test
  void asksForTheSocketsOfANodeUntilTheyAreKnown() {
    NodeEntity known = node("pve1", Node.StatusEnum.READY);
    NodeEntity silent = node("pve2", Node.StatusEnum.READY);
    when(nodes.findByProviderId(provider.getId())).thenReturn(List.of(known, silent));
    responseBody =
        """
        {"data":[{"type":"node","node":"pve1","status":"online","maxcpu":8},
                 {"type":"node","node":"pve2","status":"online","maxcpu":8}]}
        """;

    refresher.refresh(provider);
    refresher.refresh(provider);

    assertEquals(2, known.getCpuSockets());
    assertEquals(1, socketRequests);
    // Its status cannot be read, which must not fail the refresh.
    assertNull(silent.getCpuSockets());
    assertEquals(Node.StatusEnum.READY, silent.getStatus());
  }

  @Test
  void leavesTheLastReadingAloneWhenTheProviderFails() {
    when(nodes.findByProviderId(provider.getId()))
        .thenReturn(List.of(node("pve1", Node.StatusEnum.READY)));
    responseStatus = 500;
    responseBody = "{}";

    assertThrows(RuntimeException.class, () -> refresher.refresh(provider));

    verify(nodes, never()).save(any());
    verify(clusters, never()).save(any());
  }

  @Test
  void aMoveOutsideMuxonIsWrittenDownOnce() {
    NodeEntity first = node("pve1", Node.StatusEnum.READY);
    when(nodes.findByProviderId(provider.getId())).thenReturn(List.of(first));
    UUID before = UUID.randomUUID();
    ManagedVm moved = new ManagedVm(UUID.randomUUID(), "web", "100", before, false, List.of());
    ManagedVm isNew = new ManagedVm(UUID.randomUUID(), "new", "101", null, false, List.of());
    ManagedVm raced = new ManagedVm(UUID.randomUUID(), "db", "102", before, false, List.of());
    when(placements.managedVms(provider.getId())).thenReturn(List.of(moved, isNew, raced));
    when(placements.moved(eq(moved), any(), any())).thenReturn(true);
    when(placements.moved(eq(isNew), any(), any())).thenReturn(true);
    responseBody =
        """
        {"data":[{"type":"node","node":"pve1","status":"online","maxcpu":8},
                 {"type":"qemu","node":"pve1","vmid":100,"maxcpu":4,"maxmem":1073741824},
                 {"type":"qemu","node":"pve1","vmid":101,"maxcpu":4,"maxmem":1073741824},
                 {"type":"qemu","node":"pve1","vmid":102,"maxcpu":2,"maxmem":1073741824}]}
        """;

    refresher.refresh(provider);

    verify(moves).addOutside(moved.id(), before, first.getId());
    org.mockito.Mockito.verifyNoMoreInteractions(moves);
  }

  @Test
  void storesTheFactsThatPlacementNeedsAndFollowsMovedVms() {
    NodeEntity first = node("pve1", Node.StatusEnum.READY);
    when(nodes.findByProviderId(provider.getId())).thenReturn(List.of(first));
    ManagedVm moved =
        new ManagedVm(UUID.randomUUID(), "web", "100", UUID.randomUUID(), false, List.of());
    when(placements.managedVms(provider.getId())).thenReturn(List.of(moved));
    responseBody =
        """
        {"data":[{"type":"node","node":"pve1","status":"online","maxcpu":8},
                 {"type":"storage","node":"pve1","storage":"nfs"},
                 {"type":"storage","node":"pve1","storage":"local"},
                 {"type":"qemu","node":"pve1","vmid":100,"maxcpu":4,"maxmem":1073741824},
                 {"type":"qemu","node":"pve1","vmid":200,"maxcpu":2,"maxmem":1073741824}]}
        """;

    refresher.refresh(provider);

    assertEquals(List.of("local", "nfs"), first.getStorages());
    assertEquals(1, first.getOtherGuests());
    assertEquals(1024, first.getOtherMemoryMb());
    verify(placements).moved(eq(moved), eq(first.getId()), any());
    // The mappings could not be read, which says nothing about the devices.
    assertNull(first.getDevices());
  }
}
