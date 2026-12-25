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
package com.yorel.muxon.tests.vm;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import com.yorel.muxon.tests.util.VmTestUtil;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Snapshots and resize through the API, the database and the orchestrator. No hypervisor is behind
 * these tests, so every accepted job fails at the hypervisor. {@code ProxmoxVmTests} covers the
 * successful path.
 */
public class VmDayTwoTests extends BaseIntegrationTest {

  private static String tenantId;
  private static String grantId;

  @BeforeAll
  public static void setup() {
    accessToken = getAccessToken();
    ProviderTestUtil.setup(environment, accessToken);
    tenantId =
        given()
            .header("Authorization", "Bearer " + accessToken)
            .when()
            .get("/tenants")
            .jsonPath()
            .getString("items[0].id");
    Response datacenter =
        ProviderTestUtil.createMockDatacenter(
            ProviderTestUtil.generateUniqueDatacenterName(), "Datacenter for snapshot tests");
    assertStatusCode(datacenter, 201);
    Response grant =
        ProviderTestUtil.createTenantDatacenterGrant(
            tenantId, datacenter.jsonPath().getString("id"));
    assertStatusCode(grant, 201);
    grantId = grant.jsonPath().getString("id");
    VmTestUtil.setup(environment, accessToken, tenantId);
  }

  @Test
  public void testAVmThatIsNotCreatedYetIsRefused() {
    String vmId = createVm();
    // Whatever the create job has done by now, the VM is neither running nor stopped.
    assertStatusCode(post(vmId, "/resize", Map.of("cpus", 4)), 409);
    assertStatusCode(post(vmId, "/snapshots", Map.of("name", "early")), 409);
    delete(vmId);
  }

  @Test
  public void testResizeRulesAndFailedResize() {
    String vmId = createStoppedVm();

    assertStatusCode(post(vmId, "/resize", Map.of("cpus", 2)), 400);
    assertStatusCode(post(vmId, "/resize", Map.of("cpus", 0)), 400);
    assertStatusCode(
        post(vmId, "/resize", Map.of("disks", List.of(Map.of("slot", 0, "sizeMb", 1024)))), 400);
    // Far more than any grant of these tests allows, but within what the API accepts.
    environment.sql(
        "update tenant_datacenter_grants set limits = '{\"maxCpus\": 3}' where id = '"
            + grantId
            + "'");
    try {
      assertStatusCode(post(vmId, "/resize", Map.of("cpus", 64)), 422);
    } finally {
      environment.sql(
          "update tenant_datacenter_grants set limits = null where id = '" + grantId + "'");
    }

    Response accepted = post(vmId, "/resize", Map.of("cpus", 4, "memorySizeMb", 4096));
    assertStatusCode(accepted, 202);
    awaitNoJobs(vmId);

    assertJobStatus(accepted, "FAILED");
    // Nothing was applied, and nothing stays reserved.
    assertEquals(
        "2|t",
        environment.sql(
            "select spec->'compute'->>'cpus', reserved_spec is null from vms where id = '"
                + vmId
                + "'"));
    delete(vmId);
  }

  @Test
  public void testSnapshotLifecycleWhenTheHypervisorFails() {
    String vmId = createStoppedVm();
    get(vmId, "/snapshots").then().statusCode(200).body("items", empty());
    assertStatusCode(post(vmId, "/snapshots", Map.of("name", "")), 400);
    assertStatusCode(
        post(vmId, "/snapshots", Map.of("name", "memory", "include_memory", true)), 409);

    Response created = post(vmId, "/snapshots", Map.of("name", "before upgrade"));
    assertStatusCode(created, 202);
    awaitNoJobs(vmId);

    assertJobStatus(created, "FAILED");
    Response list = get(vmId, "/snapshots");
    list.then()
        .statusCode(200)
        .body("items.name", contains("before upgrade"))
        .body("items.status", contains("ERROR"))
        .body("items[0].cpus", equalTo(2));
    String snapshotId = list.jsonPath().getString("items[0].id");
    assertStatusCode(post(vmId, "/snapshots", Map.of("name", "before upgrade")), 409);
    assertStatusCode(post(vmId, "/snapshots/" + snapshotId + "/revert", null), 409);
    assertStatusCode(
        request().when().delete(vmPath(vmId) + "/snapshots/" + UUID.randomUUID()), 404);

    Response deleted = request().when().delete(vmPath(vmId) + "/snapshots/" + snapshotId);
    assertStatusCode(deleted, 202);
    awaitNoJobs(vmId);
    // The delete fails too, which must not make a snapshot that was never taken usable.
    get(vmId, "/snapshots").then().body("items.status", contains("ERROR"));
    delete(vmId);
    awaitNoJobs(vmId);
  }

  @Test
  public void testAnUnknownVmIsNotFound() {
    String unknown = UUID.randomUUID().toString();
    assertStatusCode(get(unknown, "/snapshots"), 404);
    assertStatusCode(post(unknown, "/resize", Map.of("cpus", 4)), 404);
  }

  private static String createVm() {
    Response response = VmTestUtil.createBasicVm(VmTestUtil.generateUniqueVmName(), grantId);
    assertStatusCode(response, 202);
    return response.jsonPath().getString("id");
  }

  /** A VM that looks stopped. Without a hypervisor it can only get there through the database. */
  private static String createStoppedVm() {
    String vmId = createVm();
    awaitNoJobs(vmId);
    // The job ends before the event that marks the VM as failed is applied, and that event would
    // overwrite the status set here.
    await(
        "VM " + vmId + " marked as failed",
        "select count(*) from vms where id = '" + vmId + "' and status <> 'ERROR'");
    environment.sql("update vms set status = 'STOPPED' where id = '" + vmId + "'");
    return vmId;
  }

  private static void awaitNoJobs(String vmId) {
    // The job ends first and the event about the VM follows, so wait for both.
    await(
        "The jobs of VM " + vmId + " ended",
        "select (select count(*) from jobs where target_entity_id = '"
            + vmId
            + "' and status in ('PENDING','RUNNING'))"
            + " + (select count(*) from vms where id = '"
            + vmId
            + "' and reserved_spec is not null)"
            + " + (select count(*) from vm_snapshots where vm_id = '"
            + vmId
            + "' and status in ('CREATING','DELETING','REVERTING'))");
  }

  /** Waits until the query returns 0. */
  private static void await(String what, String sql) {
    Instant deadline = Instant.now().plus(Duration.ofMinutes(3));
    while (Instant.now().isBefore(deadline)) {
      if ("0".equals(environment.sql(sql))) {
        return;
      }
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
    fail("Timed out waiting for: " + what);
  }

  private static void assertJobStatus(Response operation, String status) {
    assertEquals(
        status,
        environment.sql(
            "select status from jobs where id = '"
                + operation.jsonPath().getString("operation_id")
                + "'"));
  }

  private static RequestSpecification request() {
    return given().header("Authorization", "Bearer " + accessToken).contentType("application/json");
  }

  private static String vmPath(String vmId) {
    return "/tenants/" + tenantId + "/vms/" + vmId;
  }

  private static Response get(String vmId, String path) {
    return request().when().get(vmPath(vmId) + path);
  }

  private static Response post(String vmId, String path, Object body) {
    RequestSpecification request = request();
    if (body != null) {
      request.body(body);
    }
    return request.when().post(vmPath(vmId) + path);
  }

  private static void delete(String vmId) {
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }
}
