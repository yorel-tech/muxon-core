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
package com.yorel.muxon.services;

import com.yorel.muxon.providers.proxmox.ProxmoxClusterMembership;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Asks Proxmox whether the addresses of a provider belong together. */
@Component
class ProxmoxClusterCheck {

  void verify(String endpoint, Map<String, String> credentials) {
    ProxmoxClusterMembership.verify(endpoint, credentials);
  }

  List<ProxmoxClusterMembership.Node> nodes(String endpoint, Map<String, String> credentials) {
    return ProxmoxClusterMembership.nodes(endpoint, credentials);
  }
}
