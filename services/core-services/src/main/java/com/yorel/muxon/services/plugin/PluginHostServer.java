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

import com.yorel.muxon.plugin.sdk.PeerTrust;
import com.yorel.muxon.plugin.sdk.PluginCertificates;
import com.yorel.muxon.plugins.PluginAuthority;
import com.yorel.muxon.plugins.PluginConnections;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Answers plugins on a port of its own. A plugin shows its certificate, and may call only what its
 * accepted capabilities open.
 */
@Component
public class PluginHostServer implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(PluginHostServer.class);

  private final List<PluginHostModule> modules;
  private final ActivePlugins plugins;
  private final PluginAuthority authority;
  private final PluginConnections connections;
  private final int configuredPort;
  private volatile Server server;

  public PluginHostServer(
      List<PluginHostModule> modules,
      ActivePlugins plugins,
      PluginAuthority authority,
      PluginConnections connections,
      @Value("${muxon.plugins.port:9095}") int port) {
    this.modules = modules;
    this.plugins = plugins;
    this.authority = authority;
    this.connections = connections;
    this.configuredPort = port;
  }

  @Override
  public void start() {
    PeerTrust anyPlugin =
        new PeerTrust(
            authority.certificate(),
            c -> !PluginCertificates.MUXON.equals(PluginCertificates.nameIn(c)));
    NettyServerBuilder builder =
        NettyServerBuilder.forPort(configuredPort)
            .sslContext(PluginCertificates.server(connections.identity(), anyPlugin))
            .permitKeepAliveTime(5, TimeUnit.SECONDS)
            .intercept(new Gate(plugins, modules));
    modules.forEach(builder::addService);
    try {
      server = builder.build().start();
    } catch (IOException e) {
      throw new UncheckedIOException("Port %d for plugins".formatted(configuredPort), e);
    }
    log.info("Plugins can connect at port {}", server.getPort());
  }

  @Override
  public void stop() {
    Server running = server;
    server = null;
    if (running != null) {
      running.shutdown();
      try {
        if (!running.awaitTermination(5, TimeUnit.SECONDS)) {
          running.shutdownNow();
        }
      } catch (InterruptedException e) {
        running.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
  }

  @Override
  public boolean isRunning() {
    return server != null;
  }

  public int port() {
    return server.getPort();
  }

  /** Decides about each call, because a plugin can be disabled while it is connected. */
  static final class Gate implements ServerInterceptor {

    private final ActivePlugins plugins;

    /** By the name of the service. */
    private final Map<String, Optional<String>> capabilities = new HashMap<>();

    Gate(ActivePlugins plugins, List<PluginHostModule> modules) {
      this.plugins = plugins;
      modules.forEach(
          module ->
              capabilities.put(
                  module.bindService().getServiceDescriptor().getName(),
                  Optional.ofNullable(module.capability())));
    }

    @Override
    public <Q, A> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, A> call, Metadata headers, ServerCallHandler<Q, A> next) {
      X509Certificate certificate = certificate(call);
      if (certificate == null) {
        return refuse(call, Status.UNAUTHENTICATED.withDescription("No certificate"));
      }
      ActivePlugin plugin = plugins.find(PluginCertificates.nameIn(certificate)).orElse(null);
      Status refusal = refusal(plugin, certificate, call.getMethodDescriptor().getServiceName());
      if (refusal != null) {
        return refuse(call, refusal);
      }
      return Contexts.interceptCall(
          Context.current().withValue(PluginCaller.KEY, plugin), call, headers, next);
    }

    private Status refusal(ActivePlugin plugin, X509Certificate certificate, String service) {
      if (plugin == null) {
        return Status.PERMISSION_DENIED.withDescription("The plugin is not active");
      }
      // A connection can be older than a reset, and can outlive its certificate.
      if (PluginAuthority.issuedAt(certificate) < plugin.certificatesFrom()
          || certificate.getNotAfter().getTime() < System.currentTimeMillis()) {
        return Status.UNAUTHENTICATED.withDescription("The certificate is no longer valid");
      }
      Optional<String> capability = capabilities.get(service);
      if (capability == null) {
        return Status.PERMISSION_DENIED.withDescription("This service is not open to plugins");
      }
      return capability
          .filter(needed -> !plugin.has(needed))
          .map(
              needed ->
                  Status.PERMISSION_DENIED.withDescription(
                      "The plugin does not have the capability " + needed))
          .orElse(null);
    }

    private static X509Certificate certificate(ServerCall<?, ?> call) {
      SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
      try {
        return session == null ? null : (X509Certificate) session.getPeerCertificates()[0];
      } catch (SSLPeerUnverifiedException e) {
        return null;
      }
    }

    private static <Q, A> ServerCall.Listener<Q> refuse(ServerCall<Q, A> call, Status status) {
      call.close(status, new Metadata());
      return new ServerCall.Listener<>() {};
    }
  }
}
