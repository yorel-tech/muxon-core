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
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import io.restassured.response.Response;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Networking objects and stacks are found only through their own tenant and parents. The requests
 * are made by a system administrator, who has every permission in both tenants, so only the check
 * of the object can refuse them.
 */
public class TenantNetworkIsolationTests extends BaseIntegrationTest {

  private static String tenantId;
  private static String datacenterId;
  private static String otherTenantId;
  private static String otherVpcId;

  /** The IDs of one object of each kind, all in the first tenant, by path variable. */
  private static Map<String, String> ids;

  @BeforeAll
  public static void createObjects() {
    accessToken = getAccessToken();
    ProviderTestUtil.setup(environment, accessToken);
    tenantId = createTenant(accessToken);
    otherTenantId = createTenant(accessToken);
    Response datacenter =
        ProviderTestUtil.createMockDatacenter(
            ProviderTestUtil.generateUniqueDatacenterName(), "Datacenter for tenant isolation");
    assertStatusCode(datacenter, 201);
    datacenterId = datacenter.jsonPath().getString("id");
    for (String tenant : new String[] {tenantId, otherTenantId}) {
      assertStatusCode(ProviderTestUtil.createTenantDatacenterGrant(tenant, datacenterId), 201);
    }

    otherVpcId = insertVpc(otherTenantId);
    String vpc = insertVpc(tenantId);
    // The rows are inserted directly, so that the test needs neither an address pool nor a worker.
    String subnet =
        insert(
            "subnet (id, vpc_id, datacenter_id, name, cidr, status)",
            "'%s', '%s', 'web', '10.20.1.0/24', 'ACTIVE'".formatted(vpc, datacenterId));
    String access =
        insert(
            "subnet_rbac (id, subnet_id, principal_type, principal_id, permissions)",
            "'%s', 'ROLE', '%s', '{VIEW}'".formatted(subnet, tenantId));
    String table =
        insert("route_table (id, vpc_id, name, is_main)", "'%s', 'extra', false".formatted(vpc));
    String entry =
        insert(
            "route_table_entry (id, route_table_id, destination_cidr, target_type)",
            "'%s', '10.20.0.0/16', 'LOCAL'".formatted(table));
    String group = insert("security_group (id, vpc_id, name)", "'%s', 'web'".formatted(vpc));
    String rule =
        insert(
            "security_group_rule (id, security_group_id, direction, protocol, cidr)",
            "'%s', 'EGRESS', 'ALL', '0.0.0.0/0'".formatted(group));
    String stack =
        insert(
            "stack (id, tenant_datacenter_grant_id, name, status)",
            "(SELECT id FROM tenant_datacenter_grants WHERE tenant_id = '%s'), 'app', 'ACTIVE'"
                .formatted(tenantId));
    ids =
        Map.of(
            "vpc", vpc,
            "subnet", subnet,
            "access", access,
            "table", table,
            "entry", entry,
            "group", group,
            "rule", rule,
            "stack", stack);
  }

  /**
   * Every path is requested below the other tenant. {any} stands for the VPC of the objects, and
   * then for a VPC that the other tenant really has.
   */
  @ParameterizedTest
  @CsvSource({
    "GET, /vpcs/{vpc}",
    "PUT, /vpcs/{vpc}",
    "DELETE, /vpcs/{vpc}",
    "GET, /vpcs/{vpc}/subnets",
    "POST, /vpcs/{vpc}/subnets",
    "GET, /vpcs/{vpc}/route-tables",
    "POST, /vpcs/{vpc}/route-tables",
    "GET, /vpcs/{vpc}/security-groups",
    "POST, /vpcs/{vpc}/security-groups",
    "GET, /vpcs/{vpc}/load-balancers",
    "GET, /vpcs/{vpc}/nat-gateways",
    "POST, /vpcs/{vpc}/internet-gateway",
    "GET, /vpcs/{any}/subnets/{subnet}",
    "DELETE, /vpcs/{any}/subnets/{subnet}",
    "GET, /vpcs/{any}/subnets/{subnet}/access",
    "POST, /vpcs/{any}/subnets/{subnet}/access",
    "DELETE, /vpcs/{any}/subnets/{subnet}/access/{access}",
    "GET, /vpcs/{any}/subnets/{subnet}/prefix-delegations",
    "POST, /vpcs/{any}/subnets/{subnet}/prefix-delegations",
    "GET, /vpcs/{any}/route-tables/{table}",
    "DELETE, /vpcs/{any}/route-tables/{table}",
    "GET, /vpcs/{any}/route-tables/{table}/entries",
    "POST, /vpcs/{any}/route-tables/{table}/entries",
    "DELETE, /vpcs/{any}/route-tables/{table}/entries/{entry}",
    "GET, /vpcs/{any}/security-groups/{group}",
    "DELETE, /vpcs/{any}/security-groups/{group}",
    "GET, /vpcs/{any}/security-groups/{group}/rules",
    "POST, /vpcs/{any}/security-groups/{group}/rules",
    "DELETE, /vpcs/{any}/security-groups/{group}/rules/{rule}",
    "GET, /datacenters/{datacenter}/stacks/{stack}",
    "PUT, /datacenters/{datacenter}/stacks/{stack}",
    "DELETE, /datacenters/{datacenter}/stacks/{stack}",
  })
  public void objectsAreNotFoundThroughAnotherTenant(String method, String path) {
    String rows = rows();
    for (String vpc : new String[] {ids.get("vpc"), otherVpcId}) {
      Response response =
          as(accessToken)
              .body("{\"name\": \"changed\"}")
              .request(method, "/tenants/" + otherTenantId + resolve(path, vpc));
      assertStatusCode(response, 404);
    }
    assertEquals(rows, rows(), "The objects of the tenant must not change");
  }

  @Test
  public void objectsAreNotFoundThroughAnotherParentOfTheSameTenant() {
    String vpc = insertVpc(tenantId);
    String group = insert("security_group (id, vpc_id, name)", "'%s', 'db'".formatted(vpc));
    String rows = rows();

    for (String path :
        new String[] {
          "/vpcs/" + vpc + "/subnets/{subnet}",
          "/vpcs/" + vpc + "/security-groups/{group}",
          "/vpcs/" + vpc + "/security-groups/" + group + "/rules/{rule}",
          "/datacenters/" + UUID.randomUUID() + "/stacks/{stack}",
        }) {
      assertStatusCode(
          as(accessToken).delete("/tenants/" + tenantId + resolve(path, ids.get("vpc"))), 404);
    }
    assertEquals(rows, rows(), "The objects of the tenant must not change");
  }

  @Test
  public void aPrefixIsNotDelegatedToAStackOfAnotherTenant() {
    String otherStack =
        insert(
            "stack (id, tenant_datacenter_grant_id, name, status)",
            "(SELECT id FROM tenant_datacenter_grants WHERE tenant_id = '%s'), 'other', 'ACTIVE'"
                .formatted(otherTenantId));

    Response response =
        as(accessToken)
            .body(
                Map.of(
                    "stackId",
                    otherStack,
                    "nodeVmId",
                    UUID.randomUUID().toString(),
                    "delegatedCidr",
                    "10.20.1.64/28"))
            .post(
                "/tenants/"
                    + tenantId
                    + resolve("/vpcs/{vpc}/subnets/{subnet}/prefix-delegations", null));

    assertStatusCode(response, 404);
  }

  @Test
  public void theTenantStillReachesItsOwnObjects() {
    String vpc = insertVpc(tenantId);
    String group = insert("security_group (id, vpc_id, name)", "'%s', 'own'".formatted(vpc));
    String rule =
        insert(
            "security_group_rule (id, security_group_id, direction, protocol, cidr)",
            "'%s', 'EGRESS', 'ALL', '0.0.0.0/0'".formatted(group));
    String stack =
        insert(
            "stack (id, tenant_datacenter_grant_id, name, status)",
            "(SELECT id FROM tenant_datacenter_grants WHERE tenant_id = '%s'), 'own', 'ACTIVE'"
                .formatted(tenantId));
    String path = "/tenants/" + tenantId + "/vpcs/" + vpc;

    assertStatusCode(as(accessToken).get(path + "/security-groups/" + group), 200);
    assertStatusCode(
        as(accessToken).delete(path + "/security-groups/" + group + "/rules/" + rule), 204);
    assertStatusCode(as(accessToken).delete(path + "/security-groups/" + group), 204);
    assertStatusCode(as(accessToken).delete(path), 204);
    assertStatusCode(
        as(accessToken)
            .delete("/tenants/" + tenantId + "/datacenters/" + datacenterId + "/stacks/" + stack),
        204);
  }

  @Test
  public void aMalformedIdIsABadRequest() {
    assertStatusCode(as(accessToken).get("/tenants/" + tenantId + "/vpcs/not-an-id"), 400);
  }

  private static String resolve(String path, String anyVpc) {
    String resolved = path.replace("{datacenter}", datacenterId);
    if (anyVpc != null) {
      resolved = resolved.replace("{any}", anyVpc);
    }
    for (Map.Entry<String, String> id : ids.entrySet()) {
      resolved = resolved.replace("{" + id.getKey() + "}", id.getValue());
    }
    return resolved;
  }

  /** The content of every object that the requests name. */
  private static String rows() {
    return environment.sql(
        """
        SELECT v::text FROM vpc v WHERE id = '%1$s'
        UNION ALL SELECT s::text FROM subnet s WHERE vpc_id = '%1$s'
        UNION ALL SELECT a::text FROM subnet_rbac a WHERE subnet_id = '%2$s'
        UNION ALL SELECT t::text FROM route_table t WHERE vpc_id = '%1$s'
        UNION ALL SELECT e::text FROM route_table_entry e WHERE route_table_id = '%3$s'
        UNION ALL SELECT g::text FROM security_group g WHERE vpc_id = '%1$s'
        UNION ALL SELECT r::text FROM security_group_rule r WHERE security_group_id = '%4$s'
        UNION ALL SELECT k::text FROM stack k WHERE id = '%5$s'
        """
            .formatted(
                ids.get("vpc"),
                ids.get("subnet"),
                ids.get("table"),
                ids.get("group"),
                ids.get("stack")));
  }

  private static String insertVpc(String tenant) {
    return insert(
        "vpc (id, tenant_id, name, cidr, status)",
        "'%s', 'net-%s', '10.20.0.0/16', 'ACTIVE'".formatted(tenant, UUID.randomUUID()));
  }

  private static String insert(String columns, String values) {
    String id = UUID.randomUUID().toString();
    environment.sql("INSERT INTO %s VALUES ('%s', %s)".formatted(columns, id, values));
    return id;
  }
}
