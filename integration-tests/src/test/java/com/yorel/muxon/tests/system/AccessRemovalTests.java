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
package com.yorel.muxon.tests.system;

import static com.yorel.muxon.tests.util.AccessTestUtil.as;
import static com.yorel.muxon.tests.util.AccessTestUtil.createTenant;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import com.yorel.muxon.tests.util.VmTestUtil;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A tenant's access, and what it depends on, can be deleted once the tenant's VMs are deleted. */
public class AccessRemovalTests extends BaseIntegrationTest {

  private String tenantId;
  private String datacenterId;
  private String datacenterName;
  private String providerId;
  private String vmId;
  private String vmName;

  @BeforeEach
  public void createVm() throws InterruptedException {
    accessToken = getAccessToken();
    ProviderTestUtil.setup(environment, accessToken);
    tenantId = createTenant(accessToken);
    VmTestUtil.setup(environment, accessToken, tenantId);

    datacenterName = ProviderTestUtil.generateUniqueDatacenterName();
    Response datacenter =
        ProviderTestUtil.createMockDatacenter(datacenterName, "Datacenter to remove access from");
    assertStatusCode(datacenter, 201);
    datacenterId = datacenter.jsonPath().getString("id");
    providerId =
        environment.sql(
            "SELECT c.provider_id FROM datacenters d"
                + " JOIN node_clusters c ON c.id = d.node_cluster_id"
                + " WHERE d.id = '"
                + datacenterId
                + "'");
    Response grant = ProviderTestUtil.createTenantDatacenterGrant(tenantId, datacenterId);
    assertStatusCode(grant, 201);

    vmName = VmTestUtil.generateUniqueVmName();
    Response vm = VmTestUtil.createBasicVm(vmName, grant.jsonPath().getString("id"));
    assertStatusCode(vm, 202);
    vmId = vm.jsonPath().getString("id");
    waitForCreateJobToFail();
  }

  @Test
  public void accessThenDatacenterThenProvider() {
    assertRefused(ProviderTestUtil.deleteTenantDatacenterGrant(tenantId, datacenterId), vmName);
    assertRefused(ProviderTestUtil.deleteDatacenter(datacenterId), vmName);
    assertRefused(ProviderTestUtil.deleteProvider(providerId), datacenterName);
    assertStatusCode(VmTestUtil.getVm(vmId), 200);
    assertStatusCode(ProviderTestUtil.getTenantDatacenterGrant(tenantId, datacenterId), 200);

    markVmDeleted();

    assertStatusCode(ProviderTestUtil.deleteTenantDatacenterGrant(tenantId, datacenterId), 204);
    assertStatusCode(ProviderTestUtil.getTenantDatacenterGrant(tenantId, datacenterId), 404);
    assertStatusCode(VmTestUtil.getVm(vmId), 404);
    assertStatusCode(ProviderTestUtil.deleteDatacenter(datacenterId), 204);
    assertStatusCode(ProviderTestUtil.getDatacenter(datacenterId), 404);
    assertStatusCode(ProviderTestUtil.deleteProvider(providerId), 204);
  }

  @Test
  public void datacenterWithItsAccess() {
    markVmDeleted();

    assertStatusCode(ProviderTestUtil.deleteDatacenter(datacenterId), 204);
    assertStatusCode(ProviderTestUtil.getTenantDatacenterGrant(tenantId, datacenterId), 404);
  }

  @Test
  public void accessCanBeGivenAgain() {
    markVmDeleted();
    assertStatusCode(ProviderTestUtil.deleteTenantDatacenterGrant(tenantId, datacenterId), 204);

    Response grant = ProviderTestUtil.createTenantDatacenterGrant(tenantId, datacenterId);
    assertStatusCode(grant, 201);
    // The name of the deleted VM is free again.
    assertStatusCode(VmTestUtil.createBasicVm(vmName, grant.jsonPath().getString("id")), 202);
  }

  @Test
  public void tenantWithItsAccess() {
    assertRefused(as(accessToken).delete("/tenants/{id}", tenantId), vmName);

    markVmDeleted();

    assertStatusCode(as(accessToken).delete("/tenants/{id}", tenantId), 204);
    assertStatusCode(as(accessToken).get("/tenants/{id}", tenantId), 404);
    assertStatusCode(ProviderTestUtil.getDatacenter(datacenterId), 200);
  }

  /** No hypervisor is behind these tests. Once the job has failed, it cannot change the VM. */
  private void waitForCreateJobToFail() throws InterruptedException {
    String status = null;
    for (int second = 0; second < 60 && !"FAILED".equals(status); second++) {
      Thread.sleep(1000);
      Response jobs =
          as(accessToken).queryParam("entityId", vmId).get("/tenants/{id}/jobs", tenantId);
      assertStatusCode(jobs, 200);
      status = jobs.jsonPath().getString("jobs[0].status");
    }
    assertEquals("FAILED", status, "Status of the create job");
  }

  /** What the worker's report does after the hypervisor has deleted the VM. */
  private void markVmDeleted() {
    environment.sql("UPDATE vms SET status = 'DELETED' WHERE id = '" + vmId + "'");
  }

  private static void assertRefused(Response response, String blocker) {
    assertStatusCode(response, 409);
    response.then().body("code", equalTo("ILLEGAL_STATE")).body("message", containsString(blocker));
  }
}
