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
package com.yorel.muxon.worker;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.worker.executors.ContentTaskExecutor;
import com.yorel.muxon.worker.executors.FabricNetworkExecutor;
import com.yorel.muxon.worker.executors.NetworkTaskExecutor;
import com.yorel.muxon.worker.executors.ProviderTaskExecutor;
import com.yorel.muxon.worker.executors.VmTaskExecutor;
import com.yorel.muxon.worker.plugin.PluginResourceDispatcher;
import com.yorel.muxon.worker.plugin.PluginRouteTarget;
import com.yorel.muxon.worker.plugin.ResourceTypeRegistry;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class TaskRouter {

  @Value("${muxon.plugins.framework.enabled:true}")
  private boolean pluginFrameworkEnabled;

  @Autowired private VmTaskExecutor vmTaskExecutor;
  @Autowired private ProviderTaskExecutor providerTaskExecutor;
  @Autowired private ContentTaskExecutor contentTaskExecutor;
  @Autowired private NetworkTaskExecutor networkTaskExecutor;
  @Autowired private FabricNetworkExecutor fabricNetworkExecutor;
  @Autowired private ResourceTypeRegistry resourceTypeRegistry;
  @Autowired private PluginResourceDispatcher pluginResourceDispatcher;

  /** The entity types whose commands {@link #route} can carry out. */
  public Set<EntityType> routableTypes() {
    return EnumSet.of(
        EntityType.VM,
        EntityType.PROVIDER,
        EntityType.SUBNET,
        EntityType.VPC,
        EntityType.FABRIC_NETWORK,
        EntityType.CONTENT_LIBRARY,
        EntityType.PLUGIN_RESOURCE);
  }

  /**
   * Carries out a command and ends it.
   *
   * @throws RuntimeException when the command could not be handed to an executor. It is then not
   *     ended.
   */
  public void route(CommandMessage command) {
    if (command == null) {
      return;
    }
    EntityType type = command.entityType();
    if (type == null) {
      throw new IllegalStateException("The command has no entity type");
    }

    // Queued against the provider, but the content executor is the one that carries it out.
    if (ProviderQueueCommands.isContentCopyCommand(command.queueType())) {
      contentTaskExecutor.execute(command);
      return;
    }

    switch (type) {
      case VM -> vmTaskExecutor.execute(command);
      case PROVIDER -> providerTaskExecutor.execute(command);
      case SUBNET -> networkTaskExecutor.execute(command);
      case VPC -> {
        if (networkTaskExecutor != null) {
          networkTaskExecutor.execute(command);
        }
      }
      case FABRIC_NETWORK -> fabricNetworkExecutor.execute(command);
      case CONTENT_LIBRARY -> contentTaskExecutor.execute(command);
      case PLUGIN_RESOURCE -> routePluginResource(command);
      default -> throw new IllegalStateException("No executor for entity type " + type);
    }
  }

  /**
   * Routes a PLUGIN_RESOURCE command through the plugin framework dispatch path. The resource kind
   * is resolved from the command payload. If the plugin framework is disabled, fails fast with a
   * clear error.
   */
  private void routePluginResource(CommandMessage command) {
    if (!pluginFrameworkEnabled) {
      throw new IllegalStateException("The plugin framework is disabled");
    }

    String kind = extractKind(command);
    if (kind == null || kind.isBlank()) {
      throw new IllegalStateException("The plugin command has no 'kind'");
    }

    // 'vm' kind must never enter this path
    if ("vm".equalsIgnoreCase(kind)) {
      throw new IllegalStateException("A VM cannot be handled by a plugin");
    }

    Optional<PluginRouteTarget> target = resourceTypeRegistry.resolveKind(kind);
    if (target.isEmpty()) {
      throw new IllegalStateException("No active plugin handles the kind '" + kind + "'");
    }

    pluginResourceDispatcher.dispatch(command, target.get());
  }

  private String extractKind(CommandMessage command) {
    Object kind = command.payload().get("kind");
    return kind != null ? kind.toString() : null;
  }
}
