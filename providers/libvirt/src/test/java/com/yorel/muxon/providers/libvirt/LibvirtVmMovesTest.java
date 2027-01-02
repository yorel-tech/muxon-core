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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.IsoAttachment;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.VmMoveResult.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.libvirt.Domain.MigrateFlags;

class LibvirtVmMovesTest {

  private static final UUID VM = UUID.randomUUID();
  private static final UUID A = UUID.randomUUID();
  private static final UUID B = UUID.randomUUID();
  private static final VmMoveNode NODE_B = new VmMoveNode(B, "b");
  private static final String SHARED_DISK = "/nfs/vm.qcow2";
  private static final String LOCAL_DISK = "/images/vm.qcow2";

  /** A host in memory. */
  private static final class FakeHost implements LibvirtMoveHost {
    private DomainView domain;
    private final Map<String, PoolView> pools = new HashMap<>();
    private final Map<String, String> networks = new HashMap<>();
    private final Map<String, String> volumes = new HashMap<>();
    private long flags;
    private final List<LibvirtUsb> plugged = new ArrayList<>();
    private String defined;
    private RuntimeException failure;
    private CountDownLatch aborted;
    private boolean staysOnSource;

    FakeHost pool(String name, String type, String path) {
      pools.put(name, new PoolView(name, type, true, path));
      return this;
    }

    @Override
    public Optional<DomainView> domain(UUID vmId) {
      return Optional.ofNullable(domain);
    }

    @Override
    public Optional<PoolView> poolOfVolume(String path) {
      return pools.values().stream().filter(p -> path.startsWith(p.targetPath() + "/")).findAny();
    }

    @Override
    public Optional<PoolView> pool(String name) {
      return Optional.ofNullable(pools.get(name));
    }

    @Override
    public boolean hasVolume(String pool, String path) {
      return pool.equals(volumes.get(path));
    }

    @Override
    public long capacity(String path) {
      return 1000;
    }

    @Override
    public Optional<String> networkXml(String name) {
      return Optional.ofNullable(networks.get(name));
    }

    @Override
    public void createNetwork(String xml) {
      networks.put("net", xml);
    }

    @Override
    public void migrate(UUID vmId, LibvirtMoveHost target, long flags) {
      this.flags = flags;
      if (aborted != null) {
        try {
          aborted.await();
        } catch (InterruptedException e) {
          throw new IllegalStateException(e);
        }
        throw new IllegalStateException("operation aborted");
      }
      if (failure != null) {
        throw failure;
      }
      ((FakeHost) target).domain = domain;
      if (!staysOnSource) {
        domain = null;
      }
    }

    @Override
    public Optional<Integer> progress(UUID vmId) {
      return Optional.of(40);
    }

    @Override
    public void abort(UUID vmId) {
      aborted.countDown();
    }

    @Override
    public void define(String domainXml) {
      defined = domainXml;
    }

    @Override
    public List<String> hostDevices(List<AttachedDevice> devices) {
      return devices.stream()
          .map(
              device ->
                  device.isUsb()
                      ? LibvirtUsb.xml(device, plugged, LibvirtUsb.NAMES_PORTS)
                      : LibvirtDeviceXml.hostDevice(device.address()))
          .toList();
    }
  }

  private final FakeHost a =
      new FakeHost().pool("nfs", "netfs", "/nfs").pool("default", "dir", "/images");
  private final FakeHost b =
      new FakeHost().pool("nfs", "netfs", "/nfs").pool("default", "dir", "/images");
  private final LibvirtVmMoves moves =
      new LibvirtVmMoves(node -> node.equals(A) ? a : b, Duration.ofMillis(5));

  LibvirtVmMovesTest() {
    a.networks.put("default", "<network/>");
    b.networks.put("default", "<network/>");
  }

  private static String xml(String disk, List<IsoAttachment> isos, String device) {
    return LibvirtXmlBuilder.buildDomainXml(
        VM,
        "{\"compute\":{\"cpuCount\":2,\"memoryMb\":2048}}",
        List.of(disk),
        isos,
        null,
        false,
        List.of(),
        null,
        device == null ? List.of() : List.of(LibvirtDeviceXml.hostDevice(device)));
  }

  private void vm(boolean active, int snapshots, String xml) {
    a.domain = new LibvirtMoveHost.DomainView(active, snapshots, xml);
  }

  private VmMoveCheck check() throws Exception {
    return moves.check(VM, A, List.of(NODE_B));
  }

  private VmMoveResult move(boolean resumed, boolean cancelled, List<AttachedDevice> devices)
      throws Exception {
    return moves.move(
        new VmMoveRequest(
            VM,
            "vm-" + VM,
            A,
            B,
            List.of(new VmMoveNode(A, "a"), NODE_B),
            devices,
            resumed,
            Duration.ofMinutes(1),
            new VmMoveRequest.Watcher() {
              @Override
              public void progress(int percent) {}

              @Override
              public boolean isCancelled() {
                return cancelled;
              }
            }));
  }

  @Test
  void aVmOnASharedPoolCanMoveRunningAndStopped() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null));

    assertEquals(new VmMoveCheck(true, List.of(), List.of(), Map.of(), 0), check());
  }

  @Test
  void localDisksAreOnlyCopiedWhileTheVmRuns() throws Exception {
    vm(true, 0, xml(LOCAL_DISK, List.of(), null));
    assertEquals(List.of(), check().obstacles());
    assertEquals(1, check().obstaclesWhenStopped().size());
    assertEquals(1000, check().localDiskBytes());

    vm(false, 0, xml(LOCAL_DISK, List.of(), null));
    assertTrue(check().obstacles().getFirst().contains("local storage"));
  }

  @Test
  void aFileThatTheTargetAlreadyHasIsNeverOverwritten() throws Exception {
    vm(true, 0, xml(LOCAL_DISK, List.of(), null));
    b.volumes.put(LOCAL_DISK, "default");

    assertEquals(List.of("it already has a file " + LOCAL_DISK), check().obstaclesByNode().get(B));
  }

  @Test
  void snapshotsIsosAndDevicesAreRefused() throws Exception {
    vm(
        true,
        1,
        xml(
            SHARED_DISK,
            List.of(new IsoAttachment("/images/debian.iso", "sdc", false, Map.of())),
            "0000:01:00.0"));

    VmMoveCheck check = check();

    assertEquals(3, check.obstacles().size());
    assertEquals(2, check.obstaclesWhenStopped().size());
  }

  @Test
  void aTargetNeedsThePoolAtTheSamePathAndTheNetwork() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null));
    b.pools.clear();
    assertEquals(List.of("no storage nfs"), check().obstaclesByNode().get(B));

    b.pool("nfs", "netfs", "/other");
    assertEquals(List.of("the storage nfs is at another path"), check().obstaclesByNode().get(B));
  }

  @Test
  void flagsFollowTheStateAndNeverSkipAChecks() {
    long always = MigrateFlags.PERSIST_DEST | MigrateFlags.UNDEFINE_SOURCE;
    long live = always | MigrateFlags.LIVE | MigrateFlags.AUTO_CONVERGE;
    assertEquals(always | MigrateFlags.OFFLINE, LibvirtVmMoves.flags(false, false));
    assertEquals(live, LibvirtVmMoves.flags(true, false));
    assertEquals(live | MigrateFlags.NON_SHARED_DISK, LibvirtVmMoves.flags(true, true));
    assertEquals(0, LibvirtVmMoves.flags(true, true) & MigrateFlags.UNSAFE);
  }

  @Test
  void movesTheVmAndBringsItsNetworkAlong() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null).replace("'default'", "'net'"));
    a.networks.put("net", "<network>net</network>");

    assertEquals(VmMoveResult.moved(B), move(false, false, List.of()));
    assertEquals("<network>net</network>", b.networks.get("net"));
  }

  @Test
  void aStoppedVmGetsTheDevicesOfItsNewServer() throws Exception {
    vm(false, 0, xml(SHARED_DISK, List.of(), "0000:01:00.0"));

    assertEquals(
        Outcome.MOVED,
        move(false, false, List.of(new AttachedDevice("gpu", "10de:2330", "0000:82:00.0", null)))
            .outcome());
    assertTrue(b.defined.contains("bus='0x82'"), b.defined);
    assertFalse(b.defined.contains("bus='0x01'"), b.defined);
    assertEquals(1, LibvirtDeviceXml.hostDevicesIn(b.defined).size());
  }

  @Test
  void aStoppedVmGetsTheUsbDeviceOfItsNewServer() throws Exception {
    AttachedDevice dongle = new AttachedDevice("dongle", "usb:0529:0001", "3-2", null);
    vm(false, 0, xml(SHARED_DISK, List.of(), "0000:01:00.0"));

    // Somebody has pulled it out since the server was chosen.
    assertThrows(IllegalStateException.class, () -> move(false, false, List.of(dongle)));
    assertTrue(a.domain(VM).isPresent());

    b.plugged.add(new LibvirtUsb(3, 7, "3-2", "0529:0001", "HASP"));
    assertEquals(Outcome.MOVED, move(false, false, List.of(dongle)).outcome());
    List<String> devices = LibvirtDeviceXml.hostDevicesIn(b.defined);
    assertEquals(1, devices.size());
    assertTrue(devices.getFirst().contains("bus='3' port='2'"), devices.getFirst());
  }

  @Test
  void aFailedMoveLeavesTheVmWhereItWas() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null));
    a.failure = new IllegalStateException("unsafe migration");

    assertEquals(VmMoveResult.failed(A, "unsafe migration"), move(false, false, List.of()));
  }

  @Test
  void cancelStopsTheMove() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null));
    a.aborted = new CountDownLatch(1);

    assertEquals(VmMoveResult.cancelled(A), move(false, true, List.of()));
  }

  @Test
  void aVmOnBothHostsOrNoneIsLeftAlone() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null));
    a.staysOnSource = true;
    VmMoveResult both = move(false, false, List.of());
    assertEquals(Outcome.FAILED, both.outcome());
    assertNull(both.nodeId());
    assertTrue(both.error().contains("both servers"));

    a.domain = null;
    b.domain = null;
    VmMoveResult none = move(true, false, List.of());
    assertNull(none.nodeId());
    assertTrue(none.error().contains("neither server"));
  }

  @Test
  void afterAnInterruptedMoveTheHostsAreAskedWhereTheVmIs() throws Exception {
    vm(true, 0, xml(SHARED_DISK, List.of(), null));
    assertEquals(
        VmMoveResult.failed(A, "The move was interrupted. Try again."),
        move(true, false, List.of()));

    b.domain = a.domain;
    a.domain = null;
    assertEquals(VmMoveResult.moved(B), move(true, false, List.of()));
  }
}
