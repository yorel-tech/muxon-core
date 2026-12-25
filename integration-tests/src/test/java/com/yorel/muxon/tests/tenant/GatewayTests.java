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
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Gateways, floating IPs, and load balancers through the API, the database, and the worker. No edge
 * agent is behind these tests, so the resources must never become {@code ACTIVE}.
 */
public class GatewayTests extends BaseIntegrationTest {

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
            ProviderTestUtil.generateUniqueDatacenterName(), "Datacenter for gateways");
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
  public void vpcSubnetAndRouteTableCanBeRead() {
    ok(vpcs()).body("total", equalTo(1)).body("items.id", contains(vpcId));
    ok(vpc()).body("tenantId", equalTo(tenantId)).body("cidr", equalTo("10.20.0.0/16"));
    ok(vpc() + "/subnets").body("total", equalTo(1)).body("items.id", contains(subnetId));
    ok(vpc() + "/subnets/" + subnetId)
        .body("vpcId", equalTo(vpcId))
        .body("datacenterId", equalTo(datacenterId))
        .body("gatewayIp", equalTo("10.20.1.1"))
        .body("public", equalTo(true));
    ok(vpc() + "/subnets/" + subnetId + "/access").body("[0].subnetId", equalTo(subnetId));

    String table = mainRouteTable();
    ok(vpc() + "/route-tables/" + table).body("isMain", equalTo(true));
    ok(vpc() + "/route-tables/" + table + "/entries")
        .body("targetType", contains("LOCAL"))
        .body("routeTableId", contains(table));
  }

  @Test
  public void gatewaysAndLoadBalancerNeedAnEdgeNode() throws InterruptedException {
    assertStatusCode(
        as(accessToken).body(Map.of("name", "igw")).post(vpc() + "/internet-gateway"), 409);
    // There is no provider network and no agent behind these tests, so the subnet and the node are
    // marked active by hand. The node is removed below.
    awaitProvisioningResult();
    environment.sql("UPDATE subnet SET status = 'ACTIVE' WHERE id = '" + subnetId + "'");
    String node = registerEdgeNode();
    environment.sql("UPDATE network_edge_node SET status = 'ACTIVE' WHERE id = '" + node + "'");

    String natAddress = create(floatingIps(), Map.of("datacenterId", datacenterId));
    String lbAddress = create(floatingIps(), Map.of("datacenterId", datacenterId));
    create(vpc() + "/internet-gateway", Map.of("name", "igw"));
    String nat =
        create(
            vpc() + "/nat-gateways",
            Map.of("name", "nat", "subnetId", subnetId, "floatingIpId", natAddress));
    create(
        vpc() + "/route-tables/" + mainRouteTable() + "/entries",
        Map.of("destinationCidr", "0.0.0.0/0", "targetType", "NAT_GATEWAY", "targetId", nat));
    String loadBalancer =
        create(
            vpc() + "/load-balancers",
            Map.of(
                "name",
                "web",
                "subnetId",
                subnetId,
                "scheme",
                "INTERNET_FACING",
                "floatingIpId",
                lbAddress));
    String lb = vpc() + "/load-balancers/" + loadBalancer;
    create(lb + "/listeners", Map.of("protocol", "TCP", "port", 80, "targetPort", 8080));
    assertStatusCode(as(accessToken).delete(edgeNodes() + "/" + node), 204);
    create(lb + "/targets", Map.of("ipAddress", "10.20.1.10", "port", 8080));

    awaitWorkerResult("has no active edge node");

    ok(vpc() + "/internet-gateway").body("status", not("ACTIVE"));
    ok(vpc() + "/nat-gateways/" + nat)
        .body("status", not("ACTIVE"))
        .body("floatingIpId", equalTo(natAddress));
    ok(lb).body("status", not("ACTIVE")).body("subnetId", equalTo(subnetId));
    ok(lb + "/listeners").body("port", contains(80));
    ok(lb + "/targets").body("ipAddress", contains("10.20.1.10"));
    ok(vpc() + "/route-tables/" + mainRouteTable() + "/entries")
        .body("targetType", hasItems("LOCAL", "NAT_GATEWAY"));

    // An address in use cannot be released.
    assertStatusCode(as(accessToken).delete(floatingIps() + "/" + natAddress), 409);
    assertStatusCode(as(accessToken).delete(lb), 204);
    assertStatusCode(as(accessToken).delete(floatingIps() + "/" + lbAddress), 204);
    ok(vpc() + "/load-balancers").body("", empty());
  }

  @Test
  public void anotherTenantCannotReachTheNetwork() {
    String table = mainRouteTable();
    String other = createTenant(accessToken);
    String otherVpc =
        create("/tenants/" + other + "/vpcs", Map.of("name", "other", "cidr", "10.30.0.0/16"));

    for (String vpc :
        List.of(
            "/tenants/" + other + "/vpcs/" + vpcId, "/tenants/" + other + "/vpcs/" + otherVpc)) {
      assertStatusCode(as(accessToken).get(vpc + "/subnets/" + subnetId), 404);
      assertStatusCode(as(accessToken).delete(vpc + "/subnets/" + subnetId), 404);
      assertStatusCode(as(accessToken).get(vpc + "/route-tables/" + table + "/entries"), 404);
      assertStatusCode(as(accessToken).delete(vpc + "/route-tables/" + table), 404);
    }
    assertStatusCode(as(accessToken).delete("/tenants/" + other + "/vpcs/" + vpcId), 404);
    assertStatusCode(as(accessToken).get("/tenants/" + other + "/vpcs/" + vpcId + "/subnets"), 404);
    ok(vpc() + "/subnets/" + subnetId).body("id", equalTo(subnetId));
  }

  @Test
  public void anEdgeNodeKeepsItsCapabilities() {
    // The agent does not answer, so the node is saved but not used.
    ok(edgeNodes() + "/" + registerEdgeNode())
        .body("status", equalTo("INACTIVE"))
        .body("capabilities.agentIdentity", equalTo("edge.example.net"))
        .body("capabilities.maxNics", equalTo(16))
        .body("capabilities.upstreamOnLinkCidr", equalTo("192.0.2.0/24"))
        .body("capabilities.upstreamNextHop", nullValue());
  }

  private String registerEdgeNode() {
    return create(
        edgeNodes(),
        Map.of(
            "name", "edge",
            "host", "192.0.2.10",
            "type", "STANDARD",
            "capabilities",
                Map.of(
                    "providerVmId", "950",
                    "providerNode", "pve1",
                    "agentIdentity", "edge.example.net",
                    "managementEndpoint", "192.0.2.10:7443",
                    "publicBridge", "vmbr0",
                    "upstreamOnLinkCidr", "192.0.2.0/24",
                    "attachmentMode", "SDN_VNET",
                    "maxNics", 16,
                    "maxSubnets", 14)));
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

  private String edgeNodes() {
    return "/datacenters/" + datacenterId + "/network-edge-nodes";
  }

  private String floatingIps() {
    return "/tenants/" + tenantId + "/datacenters/" + datacenterId + "/floating-ips";
  }
}
