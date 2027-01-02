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
package com.yorel.muxon.services.placement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.DeviceKind;
import com.yorel.muxon.api.model.DeviceType;
import com.yorel.muxon.api.model.DeviceTypeNode;
import com.yorel.muxon.api.model.DeviceTypeRequest;
import com.yorel.muxon.api.model.TenantDeviceType;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.services.TenantQuotaService;
import com.yorel.muxon.services.TenantQuotaService.Usage;
import com.yorel.muxon.services.placement.DeviceTypeStore.TypeRow;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

/** The SQL runs in the integration tests. */
class DeviceTypeServiceTest {

  private final UUID datacenterId = UUID.randomUUID();
  private final UUID nodeId = UUID.randomUUID();
  private final UUID vmId = UUID.randomUUID();
  private final TypeRow dongle = row("dongle", true, "usb:dongle-a", "usb:dongle-b");
  private final TypeRow gpu = row("gpu", false, "l40s");
  private final DeviceTypeStore types = mock(DeviceTypeStore.class);
  private final PlacementStore placements = mock(PlacementStore.class);
  private final VmPlacement edition = mock(VmPlacement.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final TenantQuotaService quotas = mock(TenantQuotaService.class);
  private final DeviceTypeService service =
      new DeviceTypeService(
          types,
          placements,
          edition,
          grants,
          quotas,
          mock(AuditService.class),
          mock(IdpUserRepository.class));

  private TypeRow row(String name, boolean usb, String... sources) {
    return new TypeRow(UUID.randomUUID(), datacenterId, name, null, usb, List.of(sources));
  }

  @BeforeEach
  void setUp() {
    when(types.lockDatacenter(datacenterId)).thenReturn(true);
    offered(dongle, gpu);
    when(types.vmNames(any())).thenReturn(Map.of(vmId, "cad"));
    cluster(
        List.of(
            new NodeDevices("l40s", "L40S", List.of("0000:41:00.0", "0000:42:00.0")),
            new NodeDevices("usb:dongle-a", "Key", List.of("1-2/0529:0001")),
            new NodeDevices("usb:dongle-b", "Key", List.of("1-3/0529:0001"))));
  }

  private void offered(TypeRow... rows) {
    when(types.list(datacenterId)).thenReturn(List.of(rows));
    for (TypeRow row : rows) {
      when(types.find(datacenterId, row.id())).thenReturn(Optional.of(row));
    }
  }

  private void cluster(List<NodeDevices> devices, HeldDevice... held) {
    NodeState node =
        new NodeState(nodeId, "pve1", true, 65536, 8, null, null, null, devices, 0, 0, 0);
    when(placements.capacityOf(datacenterId))
        .thenReturn(
            new ClusterState(
                List.of(node),
                List.of(new PlacedVm(vmId, nodeId, 1024, 1, null, List.of(held))),
                List.of(),
                Set.of(),
                false));
  }

  private static DeviceTypeRequest usb(String name, String... sources) {
    return new DeviceTypeRequest().name(name).kind(DeviceKind.USB).sources(List.of(sources));
  }

  private DeviceType shown(TypeRow row) {
    return service.list(datacenterId).stream()
        .filter(type -> type.getId().equals(row.id()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void showsEachKindWithoutThePrefixOfUsb() {
    cluster(
        placements.capacityOf(datacenterId).nodes().getFirst().devices(),
        new HeldDevice(dongle.id(), "usb:dongle-a", null));

    assertEquals(
        List.of("l40s PCI 2", "dongle-a USB 1", "dongle-b USB 1"),
        service.hardware(datacenterId).getDevices().stream()
            .map(found -> found.getSource() + " " + found.getKind() + " " + found.getCount())
            .toList());
    DeviceType type = shown(dongle);
    assertEquals(DeviceKind.USB, type.getKind());
    assertEquals(List.of("dongle-a", "dongle-b"), type.getSources());
    assertEquals(
        List.of(new DeviceTypeNode().id(nodeId).name("pve1").total(2).used(1)), type.getNodes());
    assertEquals(List.of(), type.getMissing());
    assertEquals(DeviceKind.PCI, shown(gpu).getKind());
  }

  @Test
  void showsWhichVmMissesItsDevice() {
    cluster(
        List.of(
            new NodeDevices("usb:dongle-a", null, List.of()),
            new NodeDevices("usb:dongle-b", null, List.of())),
        new HeldDevice(dongle.id(), "usb:dongle-a", null));

    DeviceType type = shown(dongle);

    assertEquals(List.of(), type.getNodes());
    assertEquals(2, type.getMissing().size());
    assertEquals("dongle-a", type.getMissing().getFirst().getSource());
    assertEquals("cad", type.getMissing().getFirst().getVm().getName());
    assertEquals("dongle-b", type.getMissing().get(1).getSource());
    assertNull(type.getMissing().get(1).getVm());
  }

  @Test
  void createsAUsbTypeWithoutAnEdition() {
    assertThrows(
        EntityNotFoundException.class,
        () -> service.create(datacenterId, usb("camera", "cam-1", "cam-2", "cam-1")));
    // It is read back, which the mock does not know.
    var stored = org.mockito.ArgumentCaptor.forClass(TypeRow.class);
    verify(types).insert(stored.capture());
    assertEquals(List.of("usb:cam-1", "usb:cam-2"), stored.getValue().sources());
    assertTrue(stored.getValue().usb());
    verify(edition, never()).requirePciTypeChange();
  }

  @Test
  void aPciTypeNeedsTheEdition() {
    doThrow(new ResponseStatusException(HttpStatusCode.valueOf(422)))
        .when(edition)
        .requirePciTypeChange();
    DeviceTypeRequest request = new DeviceTypeRequest().name("a100").source("a100");

    assertThrows(ResponseStatusException.class, () -> service.create(datacenterId, request));
    assertThrows(
        ResponseStatusException.class,
        () ->
            service.update(
                datacenterId, gpu.id(), new DeviceTypeRequest().name("gpu").source("l40s")));
    // Core can still clean up.
    service.delete(datacenterId, gpu.id());
    verify(types).delete(gpu.id());
  }

  @Test
  void whatIsTakenOrHasTheWrongFormIsRefused() {
    assertThrows(
        IllegalStateException.class, () -> service.create(datacenterId, usb("Dongle", "x")));
    assertThrows(
        IllegalStateException.class, () -> service.create(datacenterId, usb("b", "dongle-b")));
    assertThrows(IllegalArgumentException.class, () -> service.create(datacenterId, usb("b")));
    assertThrows(
        IllegalArgumentException.class, () -> service.create(datacenterId, usb("b", "0529:0001")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.create(
                datacenterId, new DeviceTypeRequest().name("b").sources(List.of("x", "y"))));
    // A PCI mapping can have the name of a USB mapping.
    assertThrows(
        EntityNotFoundException.class,
        () -> service.create(datacenterId, new DeviceTypeRequest().name("b").source("dongle-a")));

    when(placements.isLibvirt(datacenterId)).thenReturn(true);
    assertThrows(
        IllegalArgumentException.class, () -> service.create(datacenterId, usb("b", "camera")));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.create(datacenterId, usb("b", "0529:0001", "0529:0002")));
  }

  @Test
  void aUsbTypeGetsMappingsAndLosesOnlyUnusedOnes() {
    cluster(List.of(), new HeldDevice(dongle.id(), "usb:dongle-a", null));

    service.update(datacenterId, dongle.id(), usb("dongle", "dongle-a", "dongle-c"));
    var stored = org.mockito.ArgumentCaptor.forClass(TypeRow.class);
    verify(types).update(stored.capture());
    assertEquals(List.of("usb:dongle-a", "usb:dongle-c"), stored.getValue().sources());

    assertThrows(
        IllegalStateException.class,
        () -> service.update(datacenterId, dongle.id(), usb("dongle", "dongle-b")));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.update(datacenterId, dongle.id(), usb("other", "dongle-a")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.update(
                datacenterId, dongle.id(), usb("dongle", "dongle-a").kind(DeviceKind.PCI)));
  }

  @Test
  void aTypeInUseKeepsWhatItStandsForAndStays() {
    when(types.vmsByType(datacenterId)).thenReturn(Map.of(gpu.id(), 1));

    assertThrows(
        IllegalStateException.class,
        () ->
            service.update(
                datacenterId, gpu.id(), new DeviceTypeRequest().name("gpu").source("a100")));
    assertThrows(IllegalStateException.class, () -> service.delete(datacenterId, gpu.id()));
    service.update(
        datacenterId,
        gpu.id(),
        new DeviceTypeRequest().name("gpu").source("l40s").description("48 GB"));
  }

  @Test
  void aTenantSeesItsLimitAndOnlyWhatItsEditionHas() {
    UUID tenantId = UUID.randomUUID();
    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(UUID.randomUUID());
    grant.setLimits(Map.of("devices", Map.of("dongle", 3)));
    when(grants.findByTenant_IdAndDatacenter_Id(tenantId, datacenterId))
        .thenReturn(Optional.of(grant));
    when(quotas.getUsage(grant.getId()))
        .thenReturn(new Usage(1, 1, 1, 1, Map.of(), Map.of("dongle", 1)));

    TenantDeviceType only =
        new TenantDeviceType().name("dongle").kind(DeviceKind.USB).limit(3).used(1).available(true);
    assertEquals(List.of(only), service.ofTenant(tenantId, datacenterId).getDeviceTypes());

    when(edition.hasEdition()).thenReturn(true);
    assertEquals(
        List.of("dongle", "gpu"),
        service.ofTenant(tenantId, datacenterId).getDeviceTypes().stream()
            .map(TenantDeviceType::getName)
            .toList());
  }
}
