/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import com.yorel.muxon.grpc.plugin.v1.CapabilityDescriptor;
import com.yorel.muxon.grpc.plugin.v1.DescribeRequest;
import com.yorel.muxon.grpc.plugin.v1.GetModuleCodeRequest;
import com.yorel.muxon.grpc.plugin.v1.HealthRequest;
import com.yorel.muxon.grpc.plugin.v1.HealthResponse;
import com.yorel.muxon.grpc.plugin.v1.PluginCapabilityServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.UiExtensionServiceGrpc;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginConnections.Context;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import com.yorel.muxon.plugins.PluginConnections.Target;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.Module;
import com.yorel.muxon.plugins.PluginUnavailableException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Finds out from the running plugin whether it does what its manifest says. */
@Component
class PluginInspector {

  private static final int MAX_MODULE_BYTES = 5 * 1024 * 1024;
  private static final Duration CODE_TIME_LIMIT = Duration.ofSeconds(30);

  /** The service that a plugin has to serve for a capability. The other types need none. */
  private static final Map<String, String> SERVICES =
      Map.of(
          "runtime",
          "RuntimeCapabilityService",
          "service",
          "ServiceCapabilityService",
          "resource-provider",
          "ResourceReconcileService",
          PluginManifest.UI,
          "UiExtensionService",
          PluginManifest.API,
          "PluginApiService",
          PluginManifest.CHECK,
          "PluginCheckService");

  private final PluginConnections connections;
  private final Duration timeLimit;

  PluginInspector(
      PluginConnections connections,
      @Value("${muxon.plugins.timeouts.health-seconds:5}") int timeLimitSeconds) {
    this.connections = connections;
    this.timeLimit = Duration.ofSeconds(timeLimitSeconds);
  }

  /**
   * @throws PluginUnavailableException when the plugin does not answer, or says that it does not
   *     work
   */
  void checkHealth(Target plugin) {
    HealthResponse health =
        connections.call(
            plugin,
            Kind.SETUP,
            timeLimit,
            Context.NONE,
            (channel, deadline) ->
                PluginCapabilityServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .checkHealth(HealthRequest.getDefaultInstance()));
    if (!health.getHealthy()) {
      throw new PluginUnavailableException(
          "The plugin "
              + plugin.name()
              + " says that it does not work"
              + (health.getStatusMessage().isBlank() ? "" : ": " + health.getStatusMessage()));
    }
  }

  /**
   * @param capabilities the types to check
   * @return the code of its modules by their ID, when {@code ui-extension} is one of the types
   */
  Map<String, byte[]> inspect(Target plugin, PluginManifest manifest, Set<String> capabilities) {
    checkHealth(plugin);
    CapabilityDescriptor description =
        connections.call(
            plugin,
            Kind.SETUP,
            timeLimit,
            Context.NONE,
            (channel, deadline) ->
                PluginCapabilityServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .describeCapabilities(DescribeRequest.getDefaultInstance()));
    int contract = Math.max(1, description.getContractVersion());
    if (!PluginManifest.SUPPORTED_CONTRACTS.contains(contract)) {
      throw new PluginRegistrationException(
          "The plugin speaks version %d of the plugin interface. Muxon supports %s."
              .formatted(contract, PluginManifest.SUPPORTED_CONTRACTS));
    }
    for (String type : capabilities.stream().sorted().toList()) {
      String service = SERVICES.get(type);
      if (service != null && !description.getImplementedServicesList().contains(service)) {
        throw new PluginRegistrationException(
            "The plugin declares %s, but does not serve %s".formatted(type, service));
      }
    }
    Map<String, byte[]> code = new LinkedHashMap<>();
    if (capabilities.contains(PluginManifest.UI)) {
      for (Module module : manifest.modules()) {
        code.put(module.id(), code(plugin, module));
      }
    }
    return code;
  }

  private byte[] code(Target plugin, Module module) {
    byte[] code =
        connections.call(
            plugin,
            Kind.SETUP,
            CODE_TIME_LIMIT,
            Context.NONE,
            (channel, deadline) ->
                UiExtensionServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .getModuleCode(
                        GetModuleCodeRequest.newBuilder().setModuleId(module.id()).build())
                    .getCode()
                    .toByteArray());
    if (code.length == 0 || code.length > MAX_MODULE_BYTES) {
      throw new PluginRegistrationException(
          "The code of the page %s is %s"
              .formatted(module.id(), code.length == 0 ? "empty" : "larger than 5 MB"));
    }
    return code;
  }
}
