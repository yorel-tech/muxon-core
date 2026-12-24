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
package com.yorel.muxon.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.ConsoleSessionConsoleType;
import com.yorel.muxon.db.model.ConsoleSessionEntity;
import com.yorel.muxon.db.model.ConsoleSessionStatus;
import com.yorel.muxon.db.repository.ConsoleSessionRepository;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

class ConsoleWebSocketHandlerTest {

  private final ConsoleSessionRepository sessions = mock(ConsoleSessionRepository.class);
  private final VncProxyService vnc = mock(VncProxyService.class);
  private final ConsoleWebSocketHandler handler =
      new ConsoleWebSocketHandler(
          sessions,
          vnc,
          mock(SpiceProxyService.class),
          mock(ConsoleUpstreamWebSocketService.class));
  private final ConsoleSessionEntity row = new ConsoleSessionEntity();
  private final WebSocketSession socket = mock(WebSocketSession.class);

  @BeforeEach
  void setUp() throws IOException {
    row.setId(UUID.randomUUID());
    row.setToken("first");
    row.setStatus(ConsoleSessionStatus.ACTIVE);
    row.setConsoleType(ConsoleSessionConsoleType.VNC);
    row.setExpiresAt(Instant.now().plusSeconds(60));
    when(sessions.findByToken("first")).thenReturn(Optional.of(row));
    when(sessions.findById(row.getId())).thenReturn(Optional.of(row));
    when(socket.getUri()).thenReturn(URI.create("ws://proxy/ws/console?token=first"));
    when(socket.getAttributes()).thenReturn(new HashMap<>());
    when(vnc.connect(any())).thenThrow(new IOException("refused"));
  }

  @Test
  void aFailedHypervisorConnectionClosesTheSession() throws Exception {
    handler.afterConnectionEstablished(socket);
    handler.afterConnectionClosed(socket, CloseStatus.SERVER_ERROR);

    assertEquals(ConsoleSessionStatus.CLOSED, row.getStatus());
  }

  @Test
  void anOldSocketLeavesANewerSessionOpen() throws Exception {
    handler.afterConnectionEstablished(socket);
    row.setToken("second");
    handler.afterConnectionClosed(socket, CloseStatus.NORMAL);

    assertEquals(ConsoleSessionStatus.ACTIVE, row.getStatus());
  }
}
