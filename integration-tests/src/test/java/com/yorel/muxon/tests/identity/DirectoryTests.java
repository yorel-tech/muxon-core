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
package com.yorel.muxon.tests.identity;

import static com.yorel.muxon.tests.util.AccessTestUtil.as;
import static com.yorel.muxon.tests.util.AccessTestUtil.createTenant;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.tests.BaseIntegrationTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.Container;
import org.testcontainers.images.builder.Transferable;

/**
 * Connects an LDAP server, gives a group a role and signs in as its members. The tests build on
 * each other, in order.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class DirectoryTests extends BaseIntegrationTest {

  private static final String PASSWORD = "Ldap-Passw0rd";

  private static final String ENTRIES =
      """
      dn: ou=people,dc=muxon,dc=test
      objectClass: organizationalUnit
      ou: people

      dn: ou=groups,dc=muxon,dc=test
      objectClass: organizationalUnit
      ou: groups

      dn: uid=alice,ou=people,dc=muxon,dc=test
      objectClass: inetOrgPerson
      uid: alice
      cn: Alice Liddell
      givenName: Alice
      sn: Liddell
      mail: alice@muxon.test
      userPassword: Ldap-Passw0rd

      dn: uid=bob,ou=people,dc=muxon,dc=test
      objectClass: inetOrgPerson
      uid: bob
      cn: Bob Stone
      givenName: Bob
      sn: Stone
      mail: bob@muxon.test
      userPassword: Ldap-Passw0rd

      dn: cn=vm-admins,ou=groups,dc=muxon,dc=test
      objectClass: groupOfNames
      cn: vm-admins
      member: uid=alice,ou=people,dc=muxon,dc=test

      dn: cn=platform,ou=groups,dc=muxon,dc=test
      objectClass: groupOfNames
      cn: platform
      member: uid=alice,ou=people,dc=muxon,dc=test
      member: uid=bob,ou=people,dc=muxon,dc=test
      """;

  private static String tenantId;
  private static String otherTenantId;
  private static String tenantMapping;

  @BeforeAll
  public static void setup() {
    accessToken = getAccessToken();
    // The suite and the class run on their own both start here, against one LDAP server.
    remove("ou=people,dc=muxon,dc=test", "ou=groups,dc=muxon,dc=test");
    ldap("ldapadd", ENTRIES);
    tenantId = createTenant(accessToken);
    otherTenantId = createTenant(accessToken);
  }

  @AfterAll
  public static void disconnect() {
    as(getAccessToken()).delete("/directory");
  }

  private static void ldap(String command, String ldif) {
    var server = environment.getDirectory();
    server.copyFileToContainer(Transferable.of(ldif), "/tmp/change.ldif");
    try {
      Container.ExecResult result =
          server.execInContainer(
              command,
              "-x",
              "-D",
              "cn=admin,dc=muxon,dc=test",
              "-w",
              com.yorel.muxon.tests.MuxonEnvironment.DB_PASSWORD,
              "-f",
              "/tmp/change.ldif");
      assertEquals(0, result.getExitCode(), result.getStderr());
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Deletes these entries and everything under them, if they are there. */
  private static void remove(String... entries) {
    for (String entry : entries) {
      try {
        environment
            .getDirectory()
            .execInContainer(
                "ldapdelete",
                "-r",
                "-x",
                "-D",
                "cn=admin,dc=muxon,dc=test",
                "-w",
                com.yorel.muxon.tests.MuxonEnvironment.DB_PASSWORD,
                entry);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private static String settings(String url, String password) {
    return """
    {"type": "ldap", "connectionUrl": "%s", "bindDn": "cn=admin,dc=muxon,dc=test",
     "usersDn": "ou=people,dc=muxon,dc=test", "groupsDn": "ou=groups,dc=muxon,dc=test"%s}
    """
        .formatted(url, password == null ? "" : ", \"bindPassword\": \"" + password + "\"");
  }

  private static Response map(String group, String role, String scope, String tenant) {
    return as(accessToken)
        .body(
            """
            {"group": "%s", "roleName": "%s", "scopeType": "%s", "tenantId": %s}
            """
                .formatted(group, role, scope, tenant == null ? "null" : "\"" + tenant + "\""))
        .post("/directory/group-mappings");
  }

  private static int vms(String token, String tenant) {
    return as(token).get("/tenants/{id}/vms", tenant).statusCode();
  }

  @Test
  @Order(1)
  public void settingsAreCheckedBeforeSaving() {
    as(accessToken)
        .body(settings("ldap://ldap:389", com.yorel.muxon.tests.MuxonEnvironment.DB_PASSWORD))
        .post("/directory/test")
        .then()
        .statusCode(200)
        .body("success", equalTo(true));
    as(accessToken)
        .body(settings("ldap://ldap:389", "wrong"))
        .post("/directory/test")
        .then()
        .statusCode(200)
        .body("success", equalTo(false));
    as(accessToken).get("/directory").then().body("configured", equalTo(false));
  }

  @Test
  @Order(2)
  public void connectedDirectoryUsersAndGroupsAreRead() {
    as(accessToken)
        .body(settings("ldap://ldap:389", com.yorel.muxon.tests.MuxonEnvironment.DB_PASSWORD))
        .put("/directory")
        .then()
        .statusCode(200)
        .body("configured", equalTo(true))
        .body("type", equalTo("ldap"))
        .body("groupsDn", equalTo("ou=groups,dc=muxon,dc=test"))
        .body("bindPassword", nullValue());

    Response accounts = as(accessToken).queryParam("q", "alice").get("/accounts");
    accounts.then().body("items", hasSize(1)).body("items[0].source", equalTo("directory"));
    accounts.then().body("items[0].firstName", equalTo("Alice"));
    accounts.then().body("items[0].lastName", equalTo("Liddell"));
    as(accessToken)
        .body("{\"enabled\": false}")
        .patch("/accounts/{id}", accounts.jsonPath().getString("items[0].id"))
        .then()
        .statusCode(409);
    as(accessToken).get("/directory/groups").then().body("items.path", hasItem("/vm-admins"));

    // The stored password is used again only for the same server.
    as(accessToken)
        .body(settings("ldap://ldap:389", null))
        .put("/directory")
        .then()
        .statusCode(200);
    as(accessToken)
        .body(settings("ldap://elsewhere:389", null))
        .put("/directory")
        .then()
        .statusCode(400);
  }

  @Test
  @Order(3)
  public void groupRoleAppliesToItsMembersOnly() {
    String alice = getAccessToken("alice", PASSWORD);
    assertEquals(403, vms(alice, tenantId));

    Response mapping = map("/vm-admins", "tenant:admin", "tenant", tenantId);
    mapping.then().statusCode(201).body("group", equalTo("/vm-admins"));
    tenantMapping = mapping.jsonPath().getString("id");

    assertEquals(200, vms(alice, tenantId));
    assertEquals(403, vms(alice, otherTenantId));
    assertEquals(403, vms(getAccessToken("bob", PASSWORD), tenantId));
    // An API token carries the owner's group role too.
    Response apiToken = as(alice).body("{\"name\": \"ci\"}").post("/me/api-tokens");
    apiToken.then().statusCode(201);
    assertEquals(200, vms(apiToken.jsonPath().getString("token"), tenantId));
    assertEquals(403, vms(apiToken.jsonPath().getString("token"), otherTenantId));
    as(accessToken)
        .get("/tenants/{id}/users", tenantId)
        .then()
        .body("items.username", hasItem("alice"))
        .body("items.subject_type", hasItem("group"))
        .body("items.group_name", hasItem("/vm-admins"));

    map("/vm-admins", "tenant:admin", "tenant", tenantId).then().statusCode(409);
    map("/no-such-group", "tenant:admin", "tenant", tenantId).then().statusCode(400);
    map("/vm-admins", "system:admin", "tenant", tenantId).then().statusCode(400);
    bind(tenantId, "group", "/vm-admins").then().statusCode(400);
  }

  private static Response bind(String tenant, String type, String subject) {
    return com.yorel.muxon.tests.util.AccessTestUtil.bind(
        accessToken, tenant, "tenant:admin", type, subject, null);
  }

  @Test
  @Order(4)
  public void removedMappingTakesTheRoleAway() {
    String alice = getAccessToken("alice", PASSWORD);
    assertEquals(200, vms(alice, tenantId));
    as(accessToken).delete("/directory/group-mappings/{id}", tenantMapping).then().statusCode(204);
    assertEquals(403, vms(alice, tenantId));
  }

  @Test
  @Order(5)
  public void leavingTheGroupTakesTheRoleAwayAtTheNextSignIn() throws InterruptedException {
    map("/platform", "system:admin", "system", null).then().statusCode(201);
    as(getAccessToken("bob", PASSWORD)).get("/tenants").then().statusCode(200);

    ldap(
        "ldapmodify",
        """
        dn: cn=platform,ou=groups,dc=muxon,dc=test
        changetype: modify
        delete: member
        member: uid=bob,ou=people,dc=muxon,dc=test
        """);
    // Tokens issued in the same second look equally new.
    Thread.sleep(1100);

    as(getAccessToken("bob", PASSWORD)).get("/tenants").then().statusCode(403);
    as(getAccessToken("alice", PASSWORD)).get("/tenants").then().statusCode(200);
  }

  @Test
  @Order(6)
  public void disconnectingRemovesMappingsAndSignIn() {
    as(accessToken).delete("/directory").then().statusCode(204);
    as(accessToken).get("/directory").then().body("configured", equalTo(false));
    as(accessToken).get("/directory/group-mappings").then().body("items", hasSize(0));
    assertThrows(RuntimeException.class, () -> getAccessToken("alice", PASSWORD));
  }
}
