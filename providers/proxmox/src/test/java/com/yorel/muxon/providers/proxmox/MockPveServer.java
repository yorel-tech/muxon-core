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
package com.yorel.muxon.providers.proxmox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-process fake PVE endpoint for transport tests. Routes are exact {@code METHOD + " " + rawPath}
 * matches with queued responses, so sequential identical requests (polling, list-then-relist) can
 * return different payloads. Everything is recorded.
 */
final class MockPveServer implements AutoCloseable {

  record RecordedRequest(String method, String rawPath, Map<String, String> headers, String body) {}

  record MockResponse(int status, String body, long delayMs) {
    MockResponse(int status, String body) {
      this(status, body, 0);
    }
  }

  private final HttpServer server;
  private final Map<String, Queue<MockResponse>> routes = new ConcurrentHashMap<>();
  private final List<RecordedRequest> requests = Collections.synchronizedList(new ArrayList<>());

  MockPveServer() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException("Unable to start mock PVE server", e);
    }
    server.createContext("/", this::handle);
    server.setExecutor(
        runnable -> {
          Thread thread = new Thread(runnable, "mock-pve");
          thread.setDaemon(true);
          thread.start();
        });
    server.start();
  }

  String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void enqueue(String method, String rawPath, int status, String body) {
    enqueueDelayed(method, rawPath, status, body, 0);
  }

  void enqueueDelayed(String method, String rawPath, int status, String body, long delayMs) {
    routes
        .computeIfAbsent(method + " " + rawPath, key -> new ArrayDeque<>())
        .add(new MockResponse(status, body, delayMs));
  }

  void enqueueGet(String rawPath, String dataJson) {
    enqueue("GET", rawPath, 200, "{\"data\":" + dataJson + "}");
  }

  List<RecordedRequest> requests() {
    synchronized (requests) {
      return List.copyOf(requests);
    }
  }

  long countRequests(String method, String rawPath) {
    return requests().stream()
        .filter(request -> request.method().equals(method) && request.rawPath().equals(rawPath))
        .count();
  }

  RecordedRequest lastRequest(String method, String rawPath) {
    List<RecordedRequest> matching =
        requests().stream()
            .filter(request -> request.method().equals(method) && request.rawPath().equals(rawPath))
            .toList();
    if (matching.isEmpty()) {
      throw new AssertionError("No recorded request for " + method + " " + rawPath);
    }
    return matching.get(matching.size() - 1);
  }

  private void handle(HttpExchange exchange) throws IOException {
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    exchange
        .getRequestHeaders()
        .forEach((name, values) -> headers.put(name, String.join(",", values)));
    requests.add(
        new RecordedRequest(
            exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), headers, body));
    Queue<MockResponse> queue =
        routes.get(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
    MockResponse response = queue == null ? null : queue.poll();
    if (response == null) {
      response = new MockResponse(404, "{\"errors\":{\"_\":\"no stub for this request\"}}");
    }
    if (response.delayMs() > 0) {
      try {
        Thread.sleep(response.delayMs());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    byte[] payload = response.body().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(response.status(), payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
