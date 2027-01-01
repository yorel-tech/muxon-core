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

import com.yorel.muxon.providers.proxmox.ProxmoxAddresses.Address;
import java.io.IOException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.CookieHandler;
import java.net.NoRouteToHostException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends each request to the address in use of a Proxmox cluster, whatever host the request names.
 * When no connection can be made, it tries the next address. A request that may have arrived is
 * never sent again. Sign-ins count on every node of a cluster.
 */
final class ProxmoxHttp extends HttpClient {

  private static final Logger log = LoggerFactory.getLogger(ProxmoxHttp.class);
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

  private final ProxmoxAddresses addresses;
  private final Map<Address, HttpClient> clients = new ConcurrentHashMap<>();

  ProxmoxHttp(ProxmoxAddresses addresses) {
    this.addresses = addresses;
    // Wrong trust settings have to show when the client is made.
    client(addresses.current());
  }

  private HttpClient client(Address address) {
    return clients.computeIfAbsent(
        address,
        a ->
            HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .sslContext(a.tls().sslContext())
                .followRedirects(Redirect.NEVER)
                .build());
  }

  @Override
  public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
      throws IOException, InterruptedException {
    IOException first = null;
    for (Address address : addresses.inOrder()) {
      try {
        HttpResponse<T> response = client(address).send(at(address, request), handler);
        if (first != null) {
          log.warn("Using {} from now on, because: {}", address, first.toString());
        }
        addresses.worked(address);
        return response;
      } catch (IOException e) {
        if (!neverConnected(e)) {
          throw e;
        }
        if (first == null) {
          first = e;
        } else {
          first.addSuppressed(e);
        }
      }
    }
    throw first;
  }

  static boolean neverConnected(IOException e) {
    return e instanceof ConnectException
        || e instanceof HttpConnectTimeoutException
        || e instanceof NoRouteToHostException
        || e instanceof UnknownHostException;
  }

  private static HttpRequest at(Address address, HttpRequest request) {
    URI uri = request.uri();
    String path = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    return HttpRequest.newBuilder(request, (name, value) -> true)
        .uri(URI.create(address.endpoint() + path))
        .build();
  }

  @Override
  public <T> CompletableFuture<HttpResponse<T>> sendAsync(
      HttpRequest request, HttpResponse.BodyHandler<T> handler) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            return send(request, handler);
          } catch (IOException e) {
            throw new CompletionException(e);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompletionException(e);
          }
        });
  }

  @Override
  public <T> CompletableFuture<HttpResponse<T>> sendAsync(
      HttpRequest request,
      HttpResponse.BodyHandler<T> handler,
      HttpResponse.PushPromiseHandler<T> pushHandler) {
    return sendAsync(request, handler);
  }

  @Override
  public void close() {
    clients.values().forEach(HttpClient::close);
  }

  @Override
  public Optional<CookieHandler> cookieHandler() {
    return Optional.empty();
  }

  @Override
  public Optional<Duration> connectTimeout() {
    return Optional.of(CONNECT_TIMEOUT);
  }

  @Override
  public Redirect followRedirects() {
    return Redirect.NEVER;
  }

  @Override
  public Optional<ProxySelector> proxy() {
    return Optional.empty();
  }

  @Override
  public SSLContext sslContext() {
    return client(addresses.current()).sslContext();
  }

  @Override
  public SSLParameters sslParameters() {
    return client(addresses.current()).sslParameters();
  }

  @Override
  public Optional<Authenticator> authenticator() {
    return Optional.empty();
  }

  @Override
  public Version version() {
    return Version.HTTP_2;
  }

  @Override
  public Optional<Executor> executor() {
    return Optional.empty();
  }
}
