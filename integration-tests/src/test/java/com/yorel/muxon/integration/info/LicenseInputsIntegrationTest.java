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
package com.yorel.muxon.integration.info;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** What Core tells about its license, and the socket counts that Enterprise licenses use. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LicenseInputsIntegrationTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private NodeRepository nodes;
  @Autowired private ProviderRepository providers;
  @LocalServerPort private int port;

  @Test
  void coreReportsItsLicenseAndNoFeaturesThatDoNotExist() throws Exception {
    HttpResponse<String> info =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/info"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());

    assertEquals(200, info.statusCode());
    assertTrue(info.body().contains("\"type\":\"core\""), info.body());
    assertFalse(info.body().contains("backup."), info.body());
  }

  @Test
  void nodesKeepTheirSocketCount() {
    ProviderEntity provider = new ProviderEntity();
    provider.setName("sockets");
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint("https://pve:8006");
    provider.setCredentials(Map.of());
    provider.setStatus("ACTIVE");
    NodeEntity node = new NodeEntity("pve1");
    node.setProvider(providers.save(provider));
    node.setStatus(Node.StatusEnum.READY);
    node.setCpuSockets(2);
    var id = nodes.saveAndFlush(node).getId();

    assertEquals(2, nodes.findById(id).orElseThrow().getCpuSockets());
    assertThrows(
        DataIntegrityViolationException.class,
        () -> db.update("UPDATE nodes SET cpu_sockets = 0 WHERE id = ?", id));
    providers.deleteById(provider.getId());
  }
}
