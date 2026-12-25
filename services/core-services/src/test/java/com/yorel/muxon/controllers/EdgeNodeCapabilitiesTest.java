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
package com.yorel.muxon.controllers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.NetworkEdgeNode;
import com.yorel.muxon.api.model.NetworkEdgeNodeCreate;
import com.yorel.muxon.api.model.NetworkEdgeNodeType;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.services.NetworkEdgeNodesService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** Without its capabilities an edge node never becomes active. */
class EdgeNodeCapabilitiesTest {

  private static final UUID DATACENTER = UUID.randomUUID();
  private static final UUID NODE = UUID.randomUUID();
  private static final String JSON = "{\"maxNics\":16}";

  private final NetworkEdgeNodesService service = mock(NetworkEdgeNodesService.class);
  private final DatacentersController controller = new DatacentersController();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(controller, "edgeNodesService", service);
    NetworkEdgeNodeEntity saved = new NetworkEdgeNodeEntity();
    saved.setCapabilities(JSON);
    when(service.register(any(), any(), any(), any(), any())).thenReturn(saved);
    when(service.update(any(), any(), any(), any(), any())).thenReturn(saved);
  }

  @Test
  void registeringSavesAndReturnsThem() {
    NetworkEdgeNode node =
        controller.createNetworkEdgeNode(DATACENTER, request(Map.of("maxNics", 16))).getBody();

    verify(service).register(eq(DATACENTER), eq("edge"), eq("edge.example.net"), any(), eq(JSON));
    assertNotNull(node);
    assertEquals(Map.of("maxNics", 16), node.getCapabilities());
  }

  @Test
  void updatingSavesThem() {
    controller.updateNetworkEdgeNode(DATACENTER, NODE, request(Map.of("maxNics", 16)));

    verify(service).update(eq(NODE), any(), any(), any(), eq(JSON));
  }

  @Test
  void updatingWithoutThemKeepsTheSavedOnes() {
    controller.updateNetworkEdgeNode(DATACENTER, NODE, request(Map.of()));

    verify(service).update(eq(NODE), any(), any(), any(), isNull());
  }

  private static NetworkEdgeNodeCreate request(Map<String, Object> capabilities) {
    NetworkEdgeNodeCreate create = new NetworkEdgeNodeCreate();
    create.setName("edge");
    create.setHost("edge.example.net");
    create.setType(NetworkEdgeNodeType.STANDARD);
    create.setCapabilities(capabilities);
    return create;
  }
}
