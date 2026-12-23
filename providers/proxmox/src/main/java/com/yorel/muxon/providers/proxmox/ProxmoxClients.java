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

import com.yorel.muxon.common.tls.HypervisorTls;
import fr.freshperf.pve4j.Proxmox;
import fr.freshperf.pve4j.SecurityConfig;
import fr.freshperf.pve4j.request.ProxmoxHttpClient;
import fr.freshperf.pve4j.util.ProxmoxApiBaseUrlBuilder;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * The only place that creates PVE4J clients, so that each one checks the server's certificate as
 * the provider's {@link HypervisorTls} settings say.
 *
 * <p>PVE4J can only verify against the JVM's CAs or not verify at all, and its insecure mode also
 * turns off host name checks for every {@link HttpClient} in the process. This class therefore
 * always asks PVE4J for its secure mode, then replaces the client's transport before the first
 * request. If a PVE4J upgrade renames the members used here, creation fails instead of falling back
 * to an unverified connection.
 */
public final class ProxmoxClients {

  private static final int DEFAULT_PORT = 8006;
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

  private ProxmoxClients() {}

  /**
   * Opens a client with the {@code apiToken} credential if there is one, or else signs in with
   * {@code username}, {@code password} and the optional {@code realm}.
   */
  public static Proxmox connect(String endpoint, Map<String, String> credentials)
      throws IOException {
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalArgumentException("Proxmox endpoint is required");
    }
    if (credentials == null) {
      throw new IllegalArgumentException("Proxmox credentials are required");
    }
    URI uri = URI.create(endpoint.contains("://") ? endpoint : "https://" + endpoint);
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw new IllegalArgumentException("Unable to parse Proxmox host from endpoint");
    }
    int port = uri.getPort() != -1 ? uri.getPort() : DEFAULT_PORT;
    HttpClient transport =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .sslContext(HypervisorTls.fromCredentials(credentials).sslContext())
            .build();

    String apiToken = credentials.get("apiToken");
    if (apiToken != null && !apiToken.isBlank()) {
      Proxmox proxmox = Proxmox.create(host, port, apiToken, SecurityConfig.secure());
      useTransport(proxmox.getHttpClient(), transport);
      return proxmox;
    }
    return signIn(
        uri.toString(),
        ProxmoxApiBaseUrlBuilder.buildApiBaseUrl(host, port),
        credentials,
        transport);
  }

  private static Proxmox signIn(
      String endpoint, String baseUrl, Map<String, String> credentials, HttpClient transport)
      throws IOException {
    // PVE4J would put the password in the URL, where the server can log it.
    ProxmoxStorageUploader.PveAuthSession session =
        new ProxmoxStorageUploader().authenticate(endpoint, credentials);
    ProxmoxHttpClient client =
        new ProxmoxHttpClient(
            baseUrl, session.pveAuthCookie(), session.csrfToken(), SecurityConfig.secure());
    useTransport(client, transport);
    try {
      Constructor<Proxmox> constructor =
          Proxmox.class.getDeclaredConstructor(ProxmoxHttpClient.class);
      constructor.setAccessible(true);
      return constructor.newInstance(client);
    } catch (ReflectiveOperationException e) {
      throw unsupported(e);
    }
  }

  private static void useTransport(ProxmoxHttpClient client, HttpClient transport) {
    try {
      Field field = ProxmoxHttpClient.class.getDeclaredField("client");
      field.setAccessible(true);
      field.set(client, transport);
    } catch (ReflectiveOperationException e) {
      throw unsupported(e);
    }
  }

  private static IllegalStateException unsupported(ReflectiveOperationException e) {
    return new IllegalStateException(
        "This PVE4J version is not supported: its TLS transport cannot be configured", e);
  }
}
