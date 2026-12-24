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
package com.yorel.muxon.providers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FabricNetworkConfigCodecTest {

  private static final String SDN_JSON =
      """
      {"schemaVersion":1,"realizationMode":"SDN","zoneId":"mxzone1","zoneType":"simple",
       "underlayBridge":"vmbr0","mtu":1500,"addressService":"PROXMOX_DHCP","manageZone":false}
      """;

  private static final String BRIDGE_VLAN_JSON =
      """
      {"schemaVersion":1,"realizationMode":"BRIDGE_VLAN","bridge":"vmbr0","bridgeType":"LINUX",
       "vlanPool":{"start":100,"end":399},"mtu":1500,"addressService":"EDGE_DHCP"}
      """;

  @Test
  void validSdnExampleDecodes() {
    FabricNetworkConfig config = FabricNetworkConfigCodec.parse(SDN_JSON);
    FabricNetworkConfig.Sdn sdn = assertInstanceOf(FabricNetworkConfig.Sdn.class, config);
    assertEquals("mxzone1", sdn.zoneId());
    assertEquals("simple", sdn.zoneType());
    assertEquals("PROXMOX_DHCP", sdn.addressService());
    assertFalse(sdn.manageZone());
  }

  @Test
  void proxmoxDhcpIsOnlyForSimpleZones() {
    String vxlan = SDN_JSON.replace("simple", "vxlan");
    FabricConfigException failure =
        assertThrows(FabricConfigException.class, () -> FabricNetworkConfigCodec.parse(vxlan));
    assertEquals("addressService", failure.getField());

    String withoutService = vxlan.replace("\"addressService\":\"PROXMOX_DHCP\",", "");
    assertEquals("NONE", FabricNetworkConfigCodec.parse(withoutService).addressService());
  }

  @Test
  void validBridgeVlanExampleDecodes() {
    FabricNetworkConfig config = FabricNetworkConfigCodec.parse(BRIDGE_VLAN_JSON);
    FabricNetworkConfig.BridgeVlan vlan =
        assertInstanceOf(FabricNetworkConfig.BridgeVlan.class, config);
    assertEquals("vmbr0", vlan.bridge());
    assertEquals(100, vlan.vlanPool().start());
    assertEquals(399, vlan.vlanPool().end());
    assertEquals("EDGE_DHCP", vlan.addressService());
  }

  @Test
  void roundTripIsStable() {
    FabricNetworkConfig parsed = FabricNetworkConfigCodec.parse(SDN_JSON);
    FabricNetworkConfig reparsed =
        FabricNetworkConfigCodec.parse(FabricNetworkConfigCodec.serialize(parsed));
    assertEquals(parsed, reparsed);
  }

  @Test
  void unknownSchemaVersionIsRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":2,\"realizationMode\":\"SDN\"}"));
    assertEquals("schemaVersion", failure.getField());
  }

  @Test
  void unknownModeIsRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":1,\"realizationMode\":\"EVPN_MESH\"}"));
    assertEquals("realizationMode", failure.getField());
  }

  @Test
  void malformedJsonIsRejected() {
    FabricConfigException failure =
        assertThrows(FabricConfigException.class, () -> FabricNetworkConfigCodec.parse("{nope"));
    assertEquals("config", failure.getField());
  }

  @Test
  void invertedVlanPoolIsRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":1,\"realizationMode\":\"BRIDGE_VLAN\",\"bridge\":\"vmbr0\","
                        + "\"vlanPool\":{\"start\":400,\"end\":100}}"));
    assertEquals("vlanPool", failure.getField());
  }

  @Test
  void reservedVlanTagsAreRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":1,\"realizationMode\":\"BRIDGE_VLAN\",\"bridge\":\"vmbr0\","
                        + "\"vlanPool\":{\"start\":1,\"end\":4095}}"));
    assertEquals("vlanPool", failure.getField());
  }

  @Test
  void unsafeVxlanMtuIsRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneId\":\"z\","
                        + "\"zoneType\":\"vxlan\",\"underlayBridge\":\"vmbr0\",\"mtu\":1300}"));
    assertEquals("mtu", failure.getField());
    assertTrue(failure.getMessage().contains("VXLAN"));
  }

  @Test
  void safeVxlanMtuIsAccepted() {
    FabricNetworkConfig config =
        FabricNetworkConfigCodec.parse(
            "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneId\":\"z\","
                + "\"zoneType\":\"vxlan\",\"underlayBridge\":\"vmbr0\",\"mtu\":1500}");
    assertInstanceOf(FabricNetworkConfig.Sdn.class, config);
  }

  @Test
  void evpnZoneIsRejectedAsEnterpriseOnly() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneId\":\"z\","
                        + "\"zoneType\":\"evpn\",\"underlayBridge\":\"vmbr0\"}"));
    assertEquals("zoneType", failure.getField());
    assertTrue(failure.getMessage().contains("Enterprise"));
  }

  @Test
  void missingZoneIdIsRejected() {
    FabricConfigException failure =
        assertThrows(
            FabricConfigException.class,
            () ->
                FabricNetworkConfigCodec.parse(
                    "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneType\":\"simple\","
                        + "\"underlayBridge\":\"vmbr0\"}"));
    assertEquals("zoneId", failure.getField());
  }
}
