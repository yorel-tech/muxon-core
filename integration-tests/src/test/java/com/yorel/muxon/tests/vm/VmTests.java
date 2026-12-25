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
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.OsSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.api.model.VmUpdateRequest;
import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import com.yorel.muxon.tests.util.VmTestUtil;
import io.restassured.response.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for VM functionality. Tests VM lifecycle operations including creation,
 * management, and deletion.
 */
public class VmTests extends BaseIntegrationTest {

  private static String tenantId;
  private static String datacenterId;
  private static String tenantDatacenterGrantId;

  @BeforeAll
  public static void setup() {
    // Get access token
    accessToken = getAccessToken();

    ProviderTestUtil.setup(environment, accessToken);

    Response tenantResponse =
        given().header("Authorization", "Bearer " + accessToken).when().get("/tenants");

    assertStatusCode(tenantResponse, 200);
    tenantId = tenantResponse.jsonPath().getString("items[0].id");

    String datacenterName = ProviderTestUtil.generateUniqueDatacenterName();
    Response datacenterResponse =
        ProviderTestUtil.createMockDatacenter(datacenterName, "Datacenter for VM tests");
    assertStatusCode(datacenterResponse, 201);
    datacenterId = datacenterResponse.jsonPath().getString("id");

    Response grantResponse = ProviderTestUtil.createTenantDatacenterGrant(tenantId, datacenterId);
    assertStatusCode(grantResponse, 201);
    tenantDatacenterGrantId = grantResponse.jsonPath().getString("id");

    VmTestUtil.setup(environment, accessToken, tenantId);
  }

  // No hypervisor is behind these tests, so a VM never gets to run. What needs a running or stopped
  // VM can only be checked for being refused.
  private static void assertRefused(Response response) {
    assertStatusCode(response, 409);
    response.then().body("code", equalTo("ILLEGAL_STATE"));
  }

  @Test
  public void testCreateBasicVm() {
    String vmName = VmTestUtil.generateUniqueVmName();

    Response response = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);

    assertStatusCode(response, 202);
    response
        .then()
        .body("id", notNullValue())
        .body("name", equalTo(vmName))
        .body("status", equalTo("PENDING"));

    String vmId = response.jsonPath().getString("id");
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testCreateVmInUnknownStorageClassIsRejected() {
    VmSpec spec = VmTestUtil.createBasicVmSpec();
    spec.getStorage().getDisks().get(0).setStorageClass("no-such-class");

    Response response =
        VmTestUtil.createVm(VmTestUtil.generateUniqueVmName(), tenantDatacenterGrantId, spec);

    assertStatusCode(response, 422);
    response.then().body("message", containsString("no-such-class"));
  }

  @Test
  public void testGrantStorageClassListAndPerClassLimits() {
    String grantPath = "/tenants/" + tenantId + "/datacenters/" + datacenterId;
    // The API requires id, tenant and datacenter in a PATCH, and empties enabledFeatures when the
    // body leaves it out, so change the grant as it was read.
    Map<String, Object> original = readGrant(grantPath);
    Map<String, Object> restricted = new HashMap<>(original);
    restricted.put("overrideSettings", Map.of("storageClasses", List.of("balanced")));
    restricted.put("limits", Map.of("maxVms", 50, "storageClassLimitsGb", Map.of("balanced", 100)));
    assertStatusCode(patchGrant(grantPath, restricted), 200);
    try {
      given()
          .header("Authorization", "Bearer " + accessToken)
          .when()
          .get(grantPath + "/storage-classes")
          .then()
          .statusCode(200)
          .body("", contains("balanced"));

      // createBasicVmSpec asks for fast-ssd, which the grant no longer lists.
      assertStatusCode(
          VmTestUtil.createBasicVm(VmTestUtil.generateUniqueVmName(), tenantDatacenterGrantId),
          422);

      VmSpec noClass = VmTestUtil.createBasicVmSpec();
      noClass.getStorage().setVmStorageClass(null);
      noClass.getStorage().getDisks().get(0).setStorageClass(null);
      assertStatusCode(
          VmTestUtil.createVm(VmTestUtil.generateUniqueVmName(), tenantDatacenterGrantId, noClass),
          422);

      VmSpec allowed = VmTestUtil.createBasicVmSpec();
      allowed.getStorage().setVmStorageClass("balanced");
      allowed.getStorage().getDisks().get(0).setStorageClass("balanced");
      Response created =
          VmTestUtil.createVm(VmTestUtil.generateUniqueVmName(), tenantDatacenterGrantId, allowed);
      assertStatusCode(created, 202);
      assertStatusCode(VmTestUtil.deleteVm(created.jsonPath().getString("id")), 200);
    } finally {
      // A null field in a PATCH changes nothing, so clear the class list explicitly.
      Map<String, Object> restored = new HashMap<>(original);
      if (original.get("overrideSettings") == null) {
        restored.put("overrideSettings", Map.of("storageClasses", List.of()));
      }
      assertStatusCode(patchGrant(grantPath, restored), 200);
    }
  }

  private static Map<String, Object> readGrant(String grantPath) {
    Response response =
        given().header("Authorization", "Bearer " + accessToken).when().get(grantPath);
    assertStatusCode(response, 200);
    return response.jsonPath().getMap("$");
  }

  private static Response patchGrant(String grantPath, Map<String, Object> body) {
    return given()
        .header("Authorization", "Bearer " + accessToken)
        .contentType("application/json")
        .body(body)
        .when()
        .patch(grantPath);
  }

  // The worker has no hypervisor to reach, so a change is accepted, fails in its job, and has to
  // leave the VM as it was.
  @Test
  public void testDiskChangeThatFailsLeavesTheVmAsItWas() {
    String vmId = createStoppedVm();
    int disks = VmTestUtil.getVm(vmId).jsonPath().getList("spec.storage.disks").size();

    Response added = post(vmId, "/disks", Map.of("sizeMb", 2048));

    assertStatusCode(added, 202);
    String jobId = added.jsonPath().getString("operation_id");
    Response job = waitForJob(jobId);
    assertEquals("VM_ADD_DISK", job.jsonPath().getString("jobType"));
    assertEquals("FAILED", job.jsonPath().getString("status"));
    await(() -> VmTestUtil.getVm(vmId).jsonPath().getList("spec.storage.disks").size() == disks);
    assertEquals("STOPPED", VmTestUtil.getVm(vmId).jsonPath().getString("status"));
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testHardwareChangesThatAreNeverAllowed() {
    String vmId = createStoppedVm();
    String vmPath = "/tenants/" + tenantId + "/vms/" + vmId;

    // The boot disk and the only network card stay.
    assertStatusCode(
        given().header("Authorization", "Bearer " + accessToken).delete(vmPath + "/disks/0"), 400);
    assertStatusCode(
        given().header("Authorization", "Bearer " + accessToken).delete(vmPath + "/nics/0"), 400);
    assertStatusCode(
        given().header("Authorization", "Bearer " + accessToken).delete(vmPath + "/disks/9"), 404);
    assertStatusCode(post(vmId, "/disks", Map.of("sizeMb", 1)), 400);
    assertStatusCode(
        post(vmId, "/disks", Map.of("sizeMb", 2048, "storageClass", "no-such-class")), 422);
    assertStatusCode(post(vmId, "/nics", Map.of("subnetId", UUID.randomUUID())), 422);
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testHardwareOfAVmThatIsNotRunningOrStoppedCannotBeChanged() {
    String vmId = createStoppedVm();
    environment.sql("UPDATE vms SET status = 'ERROR' WHERE id = '" + vmId + "'");

    assertRefused(post(vmId, "/disks", Map.of("sizeMb", 2048)));
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  /** A VM whose create job has ended, marked stopped as no hypervisor can bring it there. */
  private static String createStoppedVm() {
    Response created =
        VmTestUtil.createBasicVm(VmTestUtil.generateUniqueVmName(), tenantDatacenterGrantId);
    assertStatusCode(created, 202);
    String vmId = created.jsonPath().getString("id");
    waitForJob(created.jsonPath().getString("job.id"));
    // The failed build marks the VM a moment after its job ends, which would undo the update below.
    await(() -> "ERROR".equals(VmTestUtil.getVm(vmId).jsonPath().getString("status")));
    environment.sql("UPDATE vms SET status = 'STOPPED' WHERE id = '" + vmId + "'");
    return vmId;
  }

  private static Response post(String vmId, String path, Map<String, Object> body) {
    return given()
        .header("Authorization", "Bearer " + accessToken)
        .contentType("application/json")
        .body(body)
        .post("/tenants/" + tenantId + "/vms/" + vmId + path);
  }

  private static Response waitForJob(String jobId) {
    String path = "/tenants/" + tenantId + "/jobs/" + jobId;
    await(
        () ->
            List.of("COMPLETED", "FAILED")
                .contains(
                    given()
                        .header("Authorization", "Bearer " + accessToken)
                        .get(path)
                        .jsonPath()
                        .getString("status")));
    return given().header("Authorization", "Bearer " + accessToken).get(path);
  }

  private static void await(BooleanSupplier condition) {
    Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
    while (!condition.getAsBoolean()) {
      assertTrue(Instant.now().isBefore(deadline), "Timed out");
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @Test
  public void testCreateHighPerformanceVm() {
    String vmName = VmTestUtil.generateUniqueVmName();
    VmSpec spec = VmTestUtil.createHighPerformanceVmSpec();

    Response response = VmTestUtil.createVm(vmName, tenantDatacenterGrantId, spec);

    assertStatusCode(response, 202);
    response
        .then()
        .body("id", notNullValue())
        .body("name", equalTo(vmName))
        .body("status", equalTo("PENDING"));

    String vmId = response.jsonPath().getString("id");
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testCreateWindowsVm() {
    String vmName = VmTestUtil.generateUniqueVmName();
    VmSpec spec = VmTestUtil.createWindowsVmSpec();

    Response response = VmTestUtil.createVm(vmName, tenantDatacenterGrantId, spec);

    assertStatusCode(response, 202);
    response
        .then()
        .body("id", notNullValue())
        .body("name", equalTo(vmName))
        .body("status", equalTo("PENDING"));

    String vmId = response.jsonPath().getString("id");
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testDeleteVmWhoseBuildFailed() {
    Response created =
        VmTestUtil.createBasicVm(VmTestUtil.generateUniqueVmName(), tenantDatacenterGrantId);
    assertStatusCode(created, 202);
    String vmId = created.jsonPath().getString("id");
    // No hypervisor is behind these tests, so the build fails.
    awaitJobStatus(vmId, "VM_CREATE", "FAILED");

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);

    awaitJobStatus(vmId, "VM_DELETE", "COMPLETED");
  }

  private static void awaitJobStatus(String vmId, String jobType, String expected) {
    long deadline = System.currentTimeMillis() + 120_000;
    String status = null;
    while (System.currentTimeMillis() < deadline) {
      Response jobs =
          given()
              .header("Authorization", "Bearer " + accessToken)
              .when()
              .get("/tenants/" + tenantId + "/jobs?entityId=" + vmId);
      assertStatusCode(jobs, 200);
      status = jobs.jsonPath().getString("jobs.find { it.jobType == '" + jobType + "' }.status");
      if (expected.equals(status)) return;
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    throw new AssertionError(
        jobType + " job of VM " + vmId + " is " + status + ", not " + expected);
  }

  @Test
  public void testListVms() {
    // Create a VM first
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    Response listResponse = VmTestUtil.listVms();
    assertStatusCode(listResponse, 200);
    listResponse
        .then()
        .body("total", greaterThanOrEqualTo(1))
        .body("items", notNullValue())
        .body("items.find { it.id == '%s' }.name".formatted(vmId), equalTo(vmName));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testGetVm() {
    // Create a VM first
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    Response getResponse = VmTestUtil.getVm(vmId);
    assertStatusCode(getResponse, 200);
    getResponse
        .then()
        .body("id", equalTo(vmId))
        .body("name", equalTo(vmName))
        .body("status", equalTo("PENDING"))
        .body("tenant_datacenter_grant_id", equalTo(tenantDatacenterGrantId));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testUpdateVm() {
    // Create a VM first
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    // Update the VM
    Map<String, String> metadata = new HashMap<>();
    metadata.put("environment", "test");
    metadata.put("owner", "integration-test");

    VmUpdateRequest updateRequest =
        VmTestUtil.createVmUpdateRequest("Updated description for test VM", metadata);

    Response updateResponse = VmTestUtil.updateVm(vmId, updateRequest);
    assertStatusCode(updateResponse, 200);
    updateResponse
        .then()
        .body("description", equalTo("Updated description for test VM"))
        .body("metadata.environment", equalTo("test"))
        .body("metadata.owner", equalTo("integration-test"));

    // Verify update
    Response verifyResponse = VmTestUtil.getVm(vmId);
    assertStatusCode(verifyResponse, 200);
    verifyResponse
        .then()
        .body("description", equalTo("Updated description for test VM"))
        .body("metadata.environment", equalTo("test"));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testVmPowerOperations() {
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    assertRefused(VmTestUtil.startVm(vmId));
    assertRefused(VmTestUtil.stopVm(vmId));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testVmSuspendResumeOperations() {
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    assertRefused(VmTestUtil.suspendVm(vmId));
    assertRefused(VmTestUtil.resumeVm(vmId));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testVmRestartOperation() {
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    Response restartResponse = VmTestUtil.restartVm(vmId);
    assertStatusCode(restartResponse, 200);
    restartResponse.then().body("message", containsString("restart"));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testVmConsoleAccess() {
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    assertRefused(VmTestUtil.getVmConsole(vmId));

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  @Test
  public void testVmResourceUsage() {
    // Create a VM first
    String vmName = VmTestUtil.generateUniqueVmName();
    Response createResponse = VmTestUtil.createBasicVm(vmName, tenantDatacenterGrantId);
    assertStatusCode(createResponse, 202);
    String vmId = createResponse.jsonPath().getString("id");

    Response usageResponse = VmTestUtil.getVmResourceUsage(vmId);
    // Resource usage might not be available for all VM states
    // Accept 200 or 404 (not available)
    usageResponse.then().statusCode(anyOf(equalTo(200), equalTo(404)));

    if (usageResponse.getStatusCode() == 200) {
      usageResponse.then().body("cpu", notNullValue()).body("memory", notNullValue());
    }

    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }

  // Negative test cases

  @Test
  public void testCreateVmWithInvalidName() {
    // Try to create a VM with invalid name (empty)
    Response response = VmTestUtil.createBasicVm("", tenantDatacenterGrantId);
    assertStatusCode(response, 400);
    response.then().body("details", hasKey("name"));
  }

  @Test
  public void testCreateVmWithInvalidTenantDatacenterGrant() {
    String vmName = VmTestUtil.generateUniqueVmName();
    String invalidGrantId = UUID.randomUUID().toString();

    // Try to create a VM with invalid tenant datacenter grant
    Response response = VmTestUtil.createBasicVm(vmName, invalidGrantId);
    assertStatusCode(response, 404);
    response.then().body("message", containsString("Tenant datacenter grant"));
  }

  @Test
  public void testCreateVmWithInvalidSpec() {
    String vmName = VmTestUtil.generateUniqueVmName();

    // Create a VM spec with invalid configuration (0 CPUs)
    VmSpec invalidSpec = VmTestUtil.createBasicVmSpec();
    if (invalidSpec.getCompute() != null) {
      invalidSpec.getCompute().setCpus(0);
    }

    Response response = VmTestUtil.createVm(vmName, tenantDatacenterGrantId, invalidSpec);
    assertStatusCode(response, 400);
    response.then().body("details", hasKey(containsString("cpu")));
  }

  @Test
  public void testGetNonExistentVm() {
    String nonExistentVmId = UUID.randomUUID().toString();

    Response response = VmTestUtil.getVm(nonExistentVmId);
    assertStatusCode(response, 404);
    response.then().body("message", containsString("VM"));
  }

  @Test
  public void testUpdateNonExistentVm() {
    String nonExistentVmId = UUID.randomUUID().toString();
    VmUpdateRequest updateRequest = VmTestUtil.createVmUpdateRequest("Test update", null);

    Response response = VmTestUtil.updateVm(nonExistentVmId, updateRequest);
    assertStatusCode(response, 404);
    response.then().body("message", containsString("VM"));
  }

  @Test
  public void testDeleteNonExistentVm() {
    String nonExistentVmId = UUID.randomUUID().toString();

    Response response = VmTestUtil.deleteVm(nonExistentVmId);
    assertStatusCode(response, 404);
    response.then().body("message", containsString("VM"));
  }

  @Test
  public void testStartNonExistentVm() {
    String nonExistentVmId = UUID.randomUUID().toString();

    Response response = VmTestUtil.startVm(nonExistentVmId);
    assertStatusCode(response, 404);
    response.then().body("message", containsString("VM"));
  }

  @Test
  public void testStopNonExistentVm() {
    String nonExistentVmId = UUID.randomUUID().toString();

    Response response = VmTestUtil.stopVm(nonExistentVmId);
    assertStatusCode(response, 404);
    response.then().body("message", containsString("VM"));
  }

  @Test
  public void testVmOperationsWithoutAuthentication() {
    String vmName = VmTestUtil.generateUniqueVmName();

    // Try to create VM without authentication
    Response response =
        given()
            .contentType("application/json")
            .body("{\"name\":\"" + vmName + "\"}")
            .when()
            .post("/tenants/" + tenantId + "/vms");

    // Without a token a write is stopped by the CSRF check (403) before authentication (401).
    assertStatusCode(response, 403);
    assertStatusCode(given().when().get("/tenants/" + tenantId + "/vms"), 401);
  }

  @Test
  public void testCreateVmWithExcessiveResources() {
    String vmName = VmTestUtil.generateUniqueVmName();

    // Create a VM spec with excessive resources using the current schema
    VmSpec excessiveSpec = new VmSpec();

    ComputeSpec compute = new ComputeSpec();
    compute.setCpus(1000); // Excessive number of CPUs
    compute.setMemorySizeMb(10_000_000); // Excessive memory size
    excessiveSpec.setCompute(compute);

    // Minimal storage to satisfy schema requirements
    DiskSpec rootDisk = new DiskSpec();
    rootDisk.setSizeMb(10 * 1024);
    rootDisk.setStorageClass("ssd");

    StorageSpec storage = new StorageSpec();
    storage.setDisks(List.of(rootDisk));
    storage.setVmStorageClass("ssd");
    excessiveSpec.setStorage(storage);

    // Minimal OS configuration
    OsSpec os = new OsSpec();
    os.setType(OsSpec.TypeEnum.LINUX);
    excessiveSpec.setOs(os);

    Response response = VmTestUtil.createVm(vmName, tenantDatacenterGrantId, excessiveSpec);
    assertStatusCode(response, 400);
    response
        .then()
        .body("details", anyOf(hasKey(containsString("cpu")), hasKey(containsString("memory"))));
  }

  @Test
  public void testGuestPasswordIsNotStoredInTheCreateJob() {
    String vmName = VmTestUtil.generateUniqueVmName();
    String password = "guest-password-not-to-be-stored";
    Map<String, Object> body = new HashMap<>();
    body.put("name", vmName);
    body.put("tenant_datacenter_grant_id", tenantDatacenterGrantId);
    body.put(
        "spec",
        Map.of(
            "compute", Map.of("cpus", 1, "memorySizeMb", 1024),
            "storage", Map.of("disks", List.of(Map.of("sizeMb", 10240)))));
    body.put(
        "customization",
        Map.of(
            "osFamily",
            "linux",
            "linux",
            Map.of("users", List.of(Map.of("name", "ops", "password", password)))));

    Response response =
        given()
            .header("Authorization", "Bearer " + accessToken)
            .contentType("application/json")
            .body(body)
            .when()
            .post("/tenants/" + tenantId + "/vms");
    assertStatusCode(response, 202);
    String vmId = response.jsonPath().getString("id");

    assertEquals(
        "0",
        environment.sql(
            "select count(*) from orchestrator_queue where payload::text like '%"
                + password
                + "%'"));
    assertStatusCode(VmTestUtil.deleteVm(vmId), 200);
  }
}
