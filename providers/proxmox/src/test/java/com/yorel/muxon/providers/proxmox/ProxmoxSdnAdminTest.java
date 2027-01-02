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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnSubnetSpec;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnVnetSpec;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnZone;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxSdnAdminTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxSdnAdmin admin() {
    return new ProxmoxSdnAdmin(new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")));
  }

  private static final SdnZone ZONE =
      new SdnZone("mxabc234", "vxlan", List.of("10.0.0.1", "10.0.0.2"), 1450);

  @Test
  void zoneIsReadWithItsPeers() {
    server.enqueueGet(
        "/api2/json/cluster/sdn/zones",
        "[{\"zone\":\"lab\",\"type\":\"simple\"},{\"zone\":\"mxabc234\",\"type\":\"vxlan\","
            + "\"peers\":\"10.0.0.1, 10.0.0.2\",\"mtu\":1450}]");
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");

    assertEquals(ZONE, admin().getZone("mxabc234"));
    assertNull(admin().getZone("mxabc234"));
  }

  @Test
  void vxlanZoneIsCreatedWithPeersAndWithoutABridge() {
    server.enqueue("POST", "/api2/json/cluster/sdn/zones", 200, "{\"data\":null}");

    admin().createZone(ZONE);

    String body = server.lastRequest("POST", "/api2/json/cluster/sdn/zones").body();
    assertTrue(body.contains("zone=mxabc234"));
    assertTrue(body.contains("type=vxlan"));
    assertTrue(body.contains("peers=10.0.0.1%2C10.0.0.2"));
    assertTrue(body.contains("mtu=1450"));
    assertFalse(body.contains("bridge"));
  }

  @Test
  void aZoneThatExistsIsNotTakenOver() {
    server.enqueue(
        "POST", "/api2/json/cluster/sdn/zones", 500, "{\"errors\":{\"zone\":\"already exists\"}}");

    assertThrows(ProxmoxApiException.class, () -> admin().createZone(ZONE));
  }

  @Test
  void zoneIsChangedWithoutItsNameAndType() {
    server.enqueue("PUT", "/api2/json/cluster/sdn/zones/mxabc234", 200, "{\"data\":null}");

    admin().updateZone(ZONE);

    String body = server.lastRequest("PUT", "/api2/json/cluster/sdn/zones/mxabc234").body();
    assertTrue(body.contains("peers=10.0.0.1%2C10.0.0.2"));
    assertFalse(body.contains("zone="));
    assertFalse(body.contains("type="));
  }

  @Test
  void deletingAZoneThatIsGoneSucceeds() {
    server.enqueue(
        "DELETE",
        "/api2/json/cluster/sdn/zones/mxabc234",
        500,
        "{\"message\":\"sdn 'mxabc234' does not exist\"}");

    admin().deleteZone("mxabc234");
  }

  @Test
  void ensureVnetSendsOwnershipAlias() {
    server.enqueueGet("/api2/json/cluster/sdn/vnets", "[]");
    server.enqueue("POST", "/api2/json/cluster/sdn/vnets", 200, "{\"data\":null}");

    assertTrue(
        admin()
            .ensureVnet(new SdnVnetSpec("vnet-10", "evpn-prod", null, "muxon:provider=peering-1")));

    String body = server.lastRequest("POST", "/api2/json/cluster/sdn/vnets").body();
    assertTrue(body.contains("vnet=vnet-10"));
    assertTrue(body.contains("zone=evpn-prod"));
    assertTrue(body.contains("alias=muxon%3Aprovider%3Dpeering-1"));
  }

  @Test
  void ensureSubnetMatchesByVnetAndCidrAndPostsRepeatedDhcpRanges() {
    server.enqueueGet("/api2/json/cluster/sdn/vnets/vnet-10/subnets", "[]");
    server.enqueue("POST", "/api2/json/cluster/sdn/vnets/vnet-10/subnets", 200, "{\"data\":null}");
    server.enqueueGet(
        "/api2/json/cluster/sdn/vnets/vnet-10/subnets",
        "[{\"subnet\":\"zone1-10.0.0.0-24\",\"cidr\":\"10.0.0.0/24\",\"vnet\":\"vnet-10\",\"gateway\":\"10.0.0.1\"}]");

    String id =
        admin()
            .ensureSubnet(
                new SdnSubnetSpec(
                    "10.0.0.0/24",
                    "vnet-10",
                    "10.0.0.1",
                    List.of(
                        ProxmoxDhcpRanges.entry("10.0.0.100", "10.0.0.150"),
                        ProxmoxDhcpRanges.entry("10.0.0.200", "10.0.0.210")),
                    "10.0.0.1",
                    true));

    assertEquals("zone1-10.0.0.0-24", id);
    String body = server.lastRequest("POST", "/api2/json/cluster/sdn/vnets/vnet-10/subnets").body();
    assertTrue(body.contains("subnet=10.0.0.0%2F24"));
    assertEquals(2, body.split("dhcp-range=", -1).length - 1);
    assertTrue(body.contains("type=subnet"));
    assertTrue(body.contains("dhcp-dns-server=10.0.0.1"));
    assertTrue(body.contains("snat=1"));
  }

  @Test
  void ensureSubnetReturnsExistingIdWithoutPosting() {
    server.enqueueGet(
        "/api2/json/cluster/sdn/vnets/vnet-10/subnets",
        "[{\"subnet\":\"zone1-10.0.0.0-24\",\"cidr\":\"10.0.0.0/24\",\"vnet\":\"vnet-10\",\"gateway\":\"10.0.0.1\"}]");

    String id =
        admin()
            .ensureSubnet(
                new SdnSubnetSpec("10.0.0.0/24", "vnet-10", "10.0.0.1", null, null, null));

    assertEquals("zone1-10.0.0.0-24", id);
    assertEquals(0, server.countRequests("POST", "/api2/json/cluster/sdn/vnets/vnet-10/subnets"));
  }

  @Test
  void applySdnReturnsUpidAndRejectsEmptyData() {
    server.enqueue(
        "PUT", "/api2/json/cluster/sdn", 200, "{\"data\":\"UPID:pve1:1:2:srv:sdn:root@pam:\"}");

    assertEquals("UPID:pve1:1:2:srv:sdn:root@pam:", admin().applySdn());

    try (MockPveServer empty = new MockPveServer()) {
      empty.enqueue("PUT", "/api2/json/cluster/sdn", 200, "{\"data\":null}");
      ProxmoxSdnAdmin emptyAdmin =
          new ProxmoxSdnAdmin(new ProxmoxApiClient(empty.baseUrl(), Map.of("apiToken", "t")));
      assertThrows(ProxmoxApiException.class, emptyAdmin::applySdn);
    }
  }

  @Test
  void deletesTargetExactPaths() {
    server.enqueue("DELETE", "/api2/json/cluster/sdn/vnets/vnet-10", 200, "{\"data\":null}");
    server.enqueue(
        "DELETE",
        "/api2/json/cluster/sdn/vnets/vnet-10/subnets/zone1-10.0.0.0-24",
        200,
        "{\"data\":null}");

    admin().deleteVnet("vnet-10");
    admin().deleteSubnet("vnet-10", "zone1-10.0.0.0-24");

    assertEquals(1, server.countRequests("DELETE", "/api2/json/cluster/sdn/vnets/vnet-10"));
  }

  @Test
  void deletingAnAbsentVnetSucceeds() {
    server.enqueue(
        "DELETE",
        "/api2/json/cluster/sdn/vnets/vnet-10",
        500,
        "{\"message\":\"sdn vnet 'vnet-10' does not exist\\n\",\"data\":null}");

    admin().deleteVnet("vnet-10");
  }

  @Test
  void aWrongParameterIsNotRetried() {
    server.enqueue(
        "POST",
        "/api2/json/cluster/sdn/vnets",
        500,
        "{\"message\":\"create sdn vnet object failed: 400 Parameter verification failed.\\n"
            + "tag: missing vxlan tag\\n\",\"data\":null}");

    ProxmoxApiException failure =
        assertThrows(
            ProxmoxApiException.class,
            () -> admin().createVnet(new SdnVnetSpec("vnet-10", "zone1", null, null)));

    assertEquals(ProxmoxApiException.Kind.INVALID_REQUEST, failure.kind());
    assertFalse(failure.retryable());
  }
}
