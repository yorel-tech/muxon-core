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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.web.exceptions.FabricNetworkValidationException;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Verifies mode-specific fabric config validation on the admin create path. */
@ExtendWith(MockitoExtension.class)
class FabricNetworksServiceTest {

  @Mock private FabricNetworkRepository fabricNetworkRepository;

  @Mock private DatacenterRepository datacenterRepository;

  @InjectMocks private FabricNetworksService service;

  private UUID datacenterId;
  private UUID clusterId;

  @BeforeEach
  void setUp() {
    datacenterId = UUID.randomUUID();
    clusterId = UUID.randomUUID();
    NodeClusterEntity cluster = new NodeClusterEntity("test-cluster");
    cluster.setId(clusterId);
    DatacenterEntity dc = new DatacenterEntity();
    dc.setId(datacenterId);
    dc.setName("dc1");
    dc.setNodeCluster(cluster);
    // Shared setup; validation-failure tests stop before some of these calls.
    lenient()
        .when(datacenterRepository.findByIdWithNodeClusterAndProvider(datacenterId))
        .thenReturn(Optional.of(dc));
    lenient()
        .when(fabricNetworkRepository.existsByNodeClusterIdAndName(clusterId, "overlay"))
        .thenReturn(false);
    lenient()
        .when(fabricNetworkRepository.save(any(FabricNetworkEntity.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
  }

  private static final String SDN_CONFIG =
      "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneId\":\"mxzone1\","
          + "\"zoneType\":\"simple\",\"underlayBridge\":\"vmbr0\"}";

  @Test
  void validSdnConfigPersists() {
    FabricNetworkEntity created =
        service.create(
            datacenterId,
            "overlay",
            FabricNetworkType.BRIDGE,
            FabricNetworkRole.TENANT_OVERLAY,
            "mxzone1",
            null,
            SDN_CONFIG);
    assertEquals(SDN_CONFIG, created.getConfig());
    verify(fabricNetworkRepository).save(any(FabricNetworkEntity.class));
  }

  @Test
  void nullConfigPersistsForUnmanagedFabrics() {
    FabricNetworkEntity created =
        service.create(
            datacenterId,
            "overlay",
            FabricNetworkType.BRIDGE,
            FabricNetworkRole.TENANT_OVERLAY,
            "vmbr0",
            null,
            null);
    verify(fabricNetworkRepository).save(any(FabricNetworkEntity.class));
  }

  @Test
  void invalidVlanPoolFailsWithField() {
    String badConfig =
        "{\"schemaVersion\":1,\"realizationMode\":\"BRIDGE_VLAN\",\"bridge\":\"vmbr0\","
            + "\"vlanPool\":{\"start\":400,\"end\":100}}";
    FabricNetworkValidationException failure =
        assertThrows(
            FabricNetworkValidationException.class,
            () ->
                service.create(
                    datacenterId,
                    "overlay",
                    FabricNetworkType.VLAN,
                    FabricNetworkRole.TENANT_OVERLAY,
                    "vmbr0",
                    null,
                    badConfig));
    assertEquals("vlanPool", failure.getField());
    verify(fabricNetworkRepository, never()).save(any(FabricNetworkEntity.class));
  }

  @Test
  void unsafeVxlanMtuFailsWithField() {
    String badConfig =
        "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneId\":\"z\","
            + "\"zoneType\":\"vxlan\",\"underlayBridge\":\"vmbr0\",\"mtu\":1300}";
    FabricNetworkValidationException failure =
        assertThrows(
            FabricNetworkValidationException.class,
            () ->
                service.create(
                    datacenterId,
                    "overlay",
                    FabricNetworkType.VXLAN,
                    FabricNetworkRole.TENANT_OVERLAY,
                    "z",
                    null,
                    badConfig));
    assertEquals("mtu", failure.getField());
  }
}
