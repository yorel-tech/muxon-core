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
import com.yorel.muxon.db.model.ProviderEntity;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The addresses of one Proxmox cluster, each a node of it. Muxon uses the one that worked last, and
 * every client in this process follows when it changes.
 */
public final class ProxmoxAddresses {

  /**
   * Key in a credential map that carries the further addresses, as a JSON list of objects with
   * {@code endpoint} and an optional {@code tlsFingerprint}. It is put there for a connection and
   * is not stored with the credentials.
   */
  public static final String ADDITIONAL_KEY = ProviderEntity.ADDITIONAL_ENDPOINTS_KEY;

  private static final int DEFAULT_PORT = 8006;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The address in use of each cluster that does not use its first one. */
  private static final ConcurrentMap<List<String>, String> IN_USE = new ConcurrentHashMap<>();

  /**
   * @param credentials with the trust settings of this address
   */
  public record Address(String endpoint, Map<String, String> credentials) {

    HypervisorTls tls() {
      return HypervisorTls.fromCredentials(credentials);
    }

    @Override
    public String toString() {
      return endpoint;
    }
  }

  private final List<Address> all;
  private final List<String> key;

  private ProxmoxAddresses(List<Address> all) {
    this.all = List.copyOf(all);
    this.key = all.stream().map(Address::endpoint).toList();
  }

  public static ProxmoxAddresses of(String endpoint, Map<String, String> credentials) {
    Map<String, String> own = new HashMap<>(credentials);
    String additional = own.remove(ADDITIONAL_KEY);
    List<Address> all = new ArrayList<>();
    all.add(new Address(withoutSlash(endpoint), own));
    if (additional != null && !additional.isBlank()) {
      for (JsonNode node : JSON.readTree(additional)) {
        all.add(additional(node, own));
      }
    }
    return new ProxmoxAddresses(all);
  }

  /** A pinned fingerprint belongs to one server, so it never counts for another address. */
  private static Address additional(JsonNode node, Map<String, String> own) {
    Map<String, String> credentials = new HashMap<>(own);
    credentials.remove(HypervisorTls.FINGERPRINT_KEY);
    String fingerprint = node.path(HypervisorTls.FINGERPRINT_KEY).asString("");
    if (!fingerprint.isBlank()) {
      credentials.put(HypervisorTls.FINGERPRINT_KEY, fingerprint);
    }
    return new Address(withPort(node.path("endpoint").asString("")), credentials);
  }

  /** The address in use. */
  public Address current() {
    String inUse = IN_USE.get(key);
    return all.stream().filter(a -> a.endpoint().equals(inUse)).findFirst().orElse(all.getFirst());
  }

  List<Address> inConfiguredOrder() {
    return all;
  }

  /** All addresses, starting with the one in use. */
  List<Address> inOrder() {
    int start = all.indexOf(current());
    List<Address> ordered = new ArrayList<>(all.subList(start, all.size()));
    ordered.addAll(all.subList(0, start));
    return ordered;
  }

  void worked(Address address) {
    if (all.size() > 1) {
      IN_USE.put(key, address.endpoint());
    }
  }

  private static String withPort(String endpoint) {
    URI uri = URI.create(endpoint);
    int port = uri.getPort() == -1 ? DEFAULT_PORT : uri.getPort();
    return uri.getScheme() + "://" + uri.getHost() + ":" + port;
  }

  private static String withoutSlash(String endpoint) {
    return endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
  }
}
