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
package com.yorel.muxon.services.alerts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebhookSenderTest {

  private final WebhookSender sender = new WebhookSender();
  private final AtomicReference<String> signature = new AtomicReference<>();
  private final AtomicReference<String> body = new AtomicReference<>();
  private volatile int status = 204;
  private HttpServer server;
  private String url;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          signature.set(exchange.getRequestHeaders().getFirst("X-Muxon-Signature"));
          body.set(new String(exchange.getRequestBody().readAllBytes()));
          exchange.getResponseHeaders().add("Location", "/elsewhere");
          exchange.sendResponseHeaders(status, -1);
          exchange.close();
        });
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  void signsTheBodyWithTheSecret() {
    sender.send(url, "key", "alert.opened", "The quick brown fox jumps over the lazy dog");
    assertEquals("The quick brown fox jumps over the lazy dog", body.get());
    assertEquals(
        "sha256=f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", signature.get());
    sender.send(url, null, "alert.opened", "{}");
    assertNull(signature.get());
  }

  @Test
  void anythingButSuccessIsAFailureAndRedirectsAreNotFollowed() {
    status = 302;
    var failure = assertThrows(DeliveryException.class, () -> sender.send(url, null, "e", "{}"));
    assertEquals("The webhook answered with status 302", failure.getMessage());
    server.stop(0);
    assertThrows(DeliveryException.class, () -> sender.send(url, null, "e", "{}"));
  }
}
