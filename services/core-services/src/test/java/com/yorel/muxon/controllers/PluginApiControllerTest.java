/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.controllers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import com.yorel.muxon.grpc.plugin.v1.ApiResponse;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import com.yorel.muxon.plugins.PluginUnavailableException;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.services.plugin.PluginLicense;
import com.yorel.muxon.services.plugin.PluginRoutes;
import com.yorel.muxon.services.plugin.TestPlugins;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class PluginApiControllerTest {

  private static final UserPrincipal USER = new UserPrincipal("u", "alice", List.of());

  private final PluginConnections connections = mock(PluginConnections.class);
  private final AuditService audit = mock(AuditService.class);
  private final PluginLicense license = mock(PluginLicense.class);
  private final String tenant = "/api/v1/tenants/" + UUID.randomUUID() + "/plugins/";

  private ResponseEntity<Object> send(String method, String path, byte[] body) throws Exception {
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    beans.addBean("license", license);
    PluginApiController controller =
        new PluginApiController(
            new PluginRoutes(
                TestPlugins.active(
                    TestPlugins.plugin("report", false, "api"),
                    TestPlugins.plugin("limits", false, "api", "request-check"))),
            connections,
            mock(AuthorizationService.class),
            beans.getBeanProvider(PluginLicense.class),
            audit,
            mock(IdpUserRepository.class),
            mock(TenantRepository.class));
    MockHttpServletRequest request = new MockHttpServletRequest(method, tenant + path);
    request.setContent(body);
    return controller.tenant(request, USER);
  }

  private ResponseEntity<Object> answer(int status, String type, String body) throws Exception {
    when(connections.call(any(), eq(Kind.API), any(), any(), any()))
        .thenReturn(
            ApiResponse.newBuilder()
                .setStatus(status)
                .setContentType(type)
                .setFileName("../../a \"b\".csv")
                .setBody(ByteString.copyFromUtf8(body))
                .build());
    return send("GET", "report/items/1", new byte[0]);
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 201, 400, 404, 409, 422, 499})
  void answersToTheUserPass(int status) throws Exception {
    ResponseEntity<Object> response = answer(status, "application/json; charset=utf-8", "{}");

    assertEquals(status, response.getStatusCode().value());
    assertEquals("{}", new String((byte[]) response.getBody()));
    assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 100, 302, 500, 503, 700})
  void otherAnswersAreHidden(int status) throws Exception {
    ResponseEntity<Object> response = answer(status, "application/json", "{\"secret\":1}");

    assertEquals(502, response.getStatusCode().value());
    assertTrue(!response.getBody().toString().contains("secret"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"text/html", "image/svg+xml", "text/javascript", "", "nonsense"})
  void aTypeThatABrowserCouldRunIsRefused(String type) throws Exception {
    assertEquals(502, answer(200, type, "<script>").getStatusCode().value());
  }

  @Test
  void filesAreDownloads() throws Exception {
    ResponseEntity<Object> response = answer(200, "text/csv", "a,b");

    String disposition = response.getHeaders().getFirst("Content-Disposition");
    assertTrue(disposition.startsWith("attachment"), disposition);
    assertTrue(!disposition.contains(".."), disposition);
  }

  @Test
  void anAnswerWithoutContentNeedsNoType() throws Exception {
    assertEquals(204, answer(204, "", "").getStatusCode().value());
  }

  @Test
  void aPluginThatIsDownGives503() throws Exception {
    when(connections.call(any(), eq(Kind.API), any(), any(), any()))
        .thenThrow(new PluginUnavailableException("at 10.0.0.7"));

    ResponseEntity<Object> response = send("GET", "report/items/1", new byte[0]);

    assertEquals(503, response.getStatusCode().value());
  }

  @Test
  void aLargeRequestDoesNotReachThePlugin() throws Exception {
    assertEquals(
        413,
        send("POST", "report/items", new byte[PluginApiController.MAX_REQUEST_BYTES + 1])
            .getStatusCode()
            .value());
    verify(connections, never()).call(any(), any(), any(), any(), any());
  }

  @Test
  void onlyChangesAreAudited() throws Exception {
    answer(200, "application/json", "{}");
    verify(audit, never()).logAction(any(), any(), any(), any(), any());

    send("POST", "report/items", "{\"text\":\"private\"}".getBytes());

    verify(audit)
        .logAction(
            eq("plugin:request"),
            isNull(),
            isNull(),
            any(),
            org.mockito.ArgumentMatchers.argThat(
                data ->
                    data.toString().contains("POST /items")
                        && !data.toString().contains("private")));
  }

  @Test
  void changesOfAnEnterprisePluginNeedALicense() throws Exception {
    doThrow(new IllegalStateException("read-only")).when(license).requireWritable();
    answer(200, "application/json", "{}");

    assertThrows(
        IllegalStateException.class, () -> send("POST", "limits/items", new byte[] {'{', '}'}));
    assertEquals(200, send("GET", "limits/items/1", new byte[0]).getStatusCode().value());
    assertEquals(200, send("POST", "report/items", new byte[0]).getStatusCode().value());
  }
}
