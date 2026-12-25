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
package com.yorel.muxon.tests.tenant;

import static com.yorel.muxon.tests.util.AccessTestUtil.as;
import static com.yorel.muxon.tests.util.AccessTestUtil.createTenant;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * VPN tunnels through the API, the database, and the worker. No edge agent is behind these tests,
 * so a tunnel must never become {@code ACTIVE}.
 */
public class VpnTunnelTests extends BaseIntegrationTest {

  private static final String KEY = "integration-test-shared-key";

  private String tenantId;
  private String datacenterId;
  private String vpcId;
  private String subnetId;

  @BeforeEach
  public void createNetwork() {
    accessToken = getAccessToken();
    ProviderTestUtil.setup(environment, accessToken);
    tenantId = createTenant(accessToken);
    Response datacenter =
        ProviderTestUtil.createMockDatacenter(
            ProviderTestUtil.generateUniqueDatacenterName(), "Datacenter for VPN");
    assertStatusCode(datacenter, 201);
    datacenterId = datacenter.jsonPath().getString("id");
    assertStatusCode(ProviderTestUtil.createTenantDatacenterGrant(tenantId, datacenterId), 201);
    create(
        "/datacenters/" + datacenterId + "/public-ip-pools",
        Map.of("name", "public", "cidr", "203.0.113.0/29"));
    vpcId = create(vpcs(), Map.of("name", "app", "cidr", "10.20.0.0/16"));
    subnetId =
        create(
            vpc() + "/subnets",
            Map.of(
                "name", "web",
                "cidr", "10.20.1.0/24",
                "gatewayIp", "10.20.1.1",
                "public", true,
                "datacenterId", datacenterId));
  }

  @Test
  public void aTunnelNeedsThePolicyOfTheTenantAndTheCapabilityOfTheDatacenter() {
    String address = create(floatingIps(), Map.of("datacenterId", datacenterId));
    assertStatusCode(as(accessToken).body(tunnel(address)).post(tunnels()), 403);
    allowTenant();
    assertStatusCode(as(accessToken).body(tunnel(address)).post(tunnels()), 422);
    allowDatacenter();
    create(tunnels(), tunnel(address));
  }

  @Test
  public void aTunnelIsSavedEncryptedAndWaitsForAnEdgeNode() throws InterruptedException {
    allowTenant();
    allowDatacenter();
    awaitProvisioningResult();
    environment.sql("UPDATE subnet SET status = 'ACTIVE' WHERE id = '" + subnetId + "'");
    String address = create(floatingIps(), Map.of("datacenterId", datacenterId));

    Response created = as(accessToken).body(tunnel(address)).post(tunnels());
    assertStatusCode(created, 201);
    assertFalse(created.asString().contains(KEY));
    String tunnel = tunnels() + "/" + created.jsonPath().getString("id");
    assertFalse(environment.sql("SELECT t::text FROM vpn_tunnel t").contains(KEY));

    // The worker decrypts the key and reads the tunnel before it finds that no edge node exists.
    awaitWorkerResult("has no active edge node");
    ok(tunnel)
        .body("status", equalTo("PENDING"))
        .body("connectionState", equalTo("UNKNOWN"))
        .body("localCidrs", contains("10.20.0.0/16"))
        .body("remoteCidrs", contains("192.168.1.0/24"))
        .body("peerId", equalTo("198.51.100.2"))
        .body("preSharedKeySet", equalTo(true));
    ok(tunnels()).body("id", contains(created.jsonPath().getString("id")));

    // One tunnel for each VPC, and its address and networks are taken.
    String second = create(floatingIps(), Map.of("datacenterId", datacenterId));
    assertStatusCode(as(accessToken).body(tunnel(second)).post(tunnels()), 409);
    assertStatusCode(as(accessToken).delete(floatingIps() + "/" + address), 409);
    Map<String, Object> route = Map.of("destinationCidr", "192.168.1.0/24", "targetType", "LOCAL");
    assertStatusCode(
        as(accessToken).body(route).post(vpc() + "/route-tables/" + mainRouteTable() + "/entries"),
        409);

    Response changed =
        as(accessToken)
            .body(Map.of("remoteCidrs", List.of("192.168.8.0/24"), "peerId", "office.example.net"))
            .patch(tunnel);
    assertStatusCode(changed, 200);
    ok(tunnel)
        .body("name", equalTo("office"))
        .body("remoteCidrs", contains("192.168.8.0/24"))
        .body("peerId", equalTo("office.example.net"));
    assertStatusCode(
        as(accessToken).body(Map.of("remoteCidrs", List.of("10.20.1.0/24"))).patch(tunnel), 422);

    assertStatusCode(as(accessToken).delete(tunnel), 204);
    assertStatusCode(as(accessToken).get(tunnel), 404);
    assertStatusCode(as(accessToken).delete(floatingIps() + "/" + address), 204);
  }

  @Test
  public void anotherTenantCannotReachTheTunnel() {
    allowTenant();
    allowDatacenter();
    String address = create(floatingIps(), Map.of("datacenterId", datacenterId));
    String id = create(tunnels(), tunnel(address));
    String other = createTenant(accessToken);
    String path = "/tenants/" + other + "/vpcs/" + vpcId + "/vpn-tunnels";
    assertStatusCode(as(accessToken).get(path), 404);
    assertStatusCode(as(accessToken).get(path + "/" + id), 404);
    assertStatusCode(as(accessToken).delete(path + "/" + id), 404);
    ok(tunnels() + "/" + id).body("id", equalTo(id));
  }

  private void allowTenant() {
    assertStatusCode(
        as(accessToken)
            .body(Map.of("vpnAllowed", true))
            .put("/admin/tenants/" + tenantId + "/network-policy"),
        200);
  }

  private void allowDatacenter() {
    assertStatusCode(
        as(accessToken)
            .body(Map.of("vpnSupported", true))
            .put("/datacenters/" + datacenterId + "/network-capabilities"),
        200);
  }

  private static Map<String, Object> tunnel(String floatingIpId) {
    return Map.of(
        "name",
        "office",
        "floatingIpId",
        floatingIpId,
        "peerAddress",
        "198.51.100.2",
        "remoteCidrs",
        List.of("192.168.1.0/24"),
        "preSharedKey",
        KEY);
  }

  private String tunnels() {
    return vpc() + "/vpn-tunnels";
  }

  private void awaitProvisioningResult() throws InterruptedException {
    String query =
        "SELECT count(*) FROM network_operation WHERE resource_type = 'SUBNET'"
            + " AND status IN ('SUCCEEDED', 'FAILED') AND resource_id = '"
            + subnetId
            + "'";
    String count = "";
    for (int second = 0; second < 60 && !count.equals("1"); second++) {
      Thread.sleep(1000);
      count = environment.sql(query).trim();
    }
    assertEquals("1", count, "The worker did not finish the subnet");
  }

  private void awaitWorkerResult(String message) throws InterruptedException {
    String query =
        "SELECT coalesce(string_agg(o::text, ' '), '') FROM network_operation o"
            + " WHERE resource_type = 'VPC' AND resource_id = '"
            + vpcId
            + "'";
    String rows = "";
    for (int second = 0; second < 60 && !rows.contains(message); second++) {
      Thread.sleep(1000);
      rows = environment.sql(query);
    }
    String found = rows;
    assertTrue(found.contains(message), () -> "Results of the worker: " + found);
  }

  private String mainRouteTable() {
    return as(accessToken)
        .get(vpc() + "/route-tables")
        .jsonPath()
        .getString("find { it.isMain }.id");
  }

  private static ValidatableResponse ok(String path) {
    Response response = as(accessToken).get(path);
    assertStatusCode(response, 200);
    return response.then();
  }

  private static String create(String path, Map<String, Object> body) {
    Response response = as(accessToken).body(body).post(path);
    assertStatusCode(response, 201);
    return response.jsonPath().getString("id");
  }

  private String vpcs() {
    return "/tenants/" + tenantId + "/vpcs";
  }

  private String vpc() {
    return vpcs() + "/" + vpcId;
  }

  private String floatingIps() {
    return "/tenants/" + tenantId + "/datacenters/" + datacenterId + "/floating-ips";
  }
}
