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
package com.yorel.muxon.plugin.sdk;

import com.yorel.muxon.grpc.plugin.v1.CapabilityDescriptor;
import com.yorel.muxon.grpc.plugin.v1.DescribeRequest;
import com.yorel.muxon.grpc.plugin.v1.HealthRequest;
import com.yorel.muxon.grpc.plugin.v1.HealthResponse;
import com.yorel.muxon.grpc.plugin.v1.PluginCapabilityServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.PluginHostServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.RenewCertificateRequest;
import com.yorel.muxon.grpc.plugin.v1.RenewCertificateResponse;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs a plugin: serves its gRPC services to Muxon, offers a connection to Muxon, and renews the
 * certificate of both before it ends.
 *
 * <pre>{@code
 * MuxonPlugin plugin =
 *     MuxonPlugin.named("sample", "1.0.0")
 *         .port(9100)
 *         .muxon("core-services:9095")
 *         .firstCertificate(new FolderIdentityStore(Path.of("/run/secrets/plugin")))
 *         .store(new FolderIdentityStore(Path.of("/var/lib/sample")))
 *         .service(new SampleApi())
 *         .start();
 * }</pre>
 */
public final class MuxonPlugin implements AutoCloseable {

  /** The version of the interface that this library speaks. */
  public static final int CONTRACT_VERSION = 1;

  static final Duration RENEW_BEFORE = Duration.ofDays(30);
  private static final int MAX_MESSAGE_BYTES = 11 * 1024 * 1024;
  private static final Logger log = LoggerFactory.getLogger(MuxonPlugin.class);

  private final Builder settings;
  private final ScheduledExecutorService renewals =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("muxon-plugin-certificate").factory());

  private volatile PluginIdentity identity;
  private volatile Server server;
  private volatile ManagedChannel muxon;
  private int port;

  private MuxonPlugin(Builder settings) {
    this.settings = settings;
  }

  public static Builder named(String name, String version) {
    return new Builder(name, version);
  }

  /** The settings of a plugin before it starts. */
  public static final class Builder {
    private final String name;
    private final String version;
    private final List<BindableService> services = new ArrayList<>();
    private int port = 9100;
    private String muxon;
    private IdentityStore first;
    private IdentityStore store;
    private Supplier<String> problem = () -> null;

    private Builder(String name, String version) {
      this.name = name;
      this.version = version;
    }

    public Builder port(int port) {
      this.port = port;
      return this;
    }

    /** Host and port at which Muxon answers plugins. */
    public Builder muxon(String address) {
      this.muxon = address;
      return this;
    }

    /** The certificate that Muxon handed over. */
    public Builder firstCertificate(IdentityStore first) {
      this.first = first;
      return this;
    }

    /** Where renewed certificates are kept. Each copy of a plugin may have a store of its own. */
    public Builder store(IdentityStore store) {
      this.store = store;
      return this;
    }

    public Builder service(BindableService service) {
      services.add(service);
      return this;
    }

    /** Says what is wrong with the plugin, or null when it works. */
    public Builder health(Supplier<String> problem) {
      this.problem = problem;
      return this;
    }

    public MuxonPlugin start() throws IOException {
      MuxonPlugin plugin = new MuxonPlugin(this);
      plugin.start();
      return plugin;
    }
  }

  private void start() throws IOException {
    identity = newest();
    if (!settings.name.equals(identity.name())) {
      throw new IllegalStateException(
          "The certificate is for the plugin " + identity.name() + ", not " + settings.name);
    }
    port = settings.port;
    use(identity);
    renewals.scheduleWithFixedDelay(this::renewIfNeeded, 1, 60, TimeUnit.MINUTES);
  }

  /**
   * After a reset, an administrator hands over a new first certificate. It is then newer than the
   * stored one, which Muxon no longer accepts.
   */
  private PluginIdentity newest() {
    Optional<PluginIdentity> given =
        settings.first == null ? Optional.empty() : settings.first.load();
    Optional<PluginIdentity> renewed =
        settings.store == null ? Optional.empty() : settings.store.load();
    if (given.isPresent() && renewed.isPresent()) {
      boolean sameAuthority = given.get().authority().equals(renewed.get().authority());
      return sameAuthority && isNewer(renewed.get(), given.get()) ? renewed.get() : given.get();
    }
    return renewed
        .or(() -> given)
        .orElseThrow(() -> new IllegalStateException("There is no certificate from Muxon"));
  }

  /** Muxon puts the time of issue at the start of the serial number. */
  private static boolean isNewer(PluginIdentity one, PluginIdentity other) {
    return one.certificate().getSerialNumber().compareTo(other.certificate().getSerialNumber()) > 0;
  }

  private synchronized void use(PluginIdentity next) throws IOException {
    PeerTrust onlyMuxon = PeerTrust.muxon(next.authority());
    Server oldServer = server;
    ManagedChannel oldChannel = muxon;
    if (oldServer != null) {
      stop(oldServer);
    }
    NettyServerBuilder builder =
        NettyServerBuilder.forPort(port)
            .sslContext(PluginCertificates.server(next, onlyMuxon))
            .maxInboundMessageSize(MAX_MESSAGE_BYTES)
            .permitKeepAliveTime(5, TimeUnit.SECONDS);
    List<String> names = new ArrayList<>();
    for (BindableService service : settings.services) {
      ServerServiceDefinition definition = service.bindService();
      names.add(definition.getServiceDescriptor().getName());
      builder.addService(definition);
    }
    server = builder.addService(new Capabilities(names)).build().start();
    port = server.getPort();
    if (settings.muxon != null) {
      muxon =
          NettyChannelBuilder.forTarget(settings.muxon)
              .sslContext(PluginCertificates.client(next, onlyMuxon))
              .overrideAuthority(PluginCertificates.hostOf(PluginCertificates.MUXON))
              .maxInboundMessageSize(MAX_MESSAGE_BYTES)
              .build();
    }
    identity = next;
    if (oldChannel != null) {
      oldChannel.shutdown();
    }
  }

  private static void stop(Server server) {
    server.shutdown();
    try {
      if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
        server.shutdownNow();
        server.awaitTermination(5, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      server.shutdownNow();
    }
  }

  private void renewIfNeeded() {
    Instant ends = identity.certificate().getNotAfter().toInstant();
    if (Instant.now().isBefore(ends.minus(RENEW_BEFORE))) {
      return;
    }
    try {
      renew();
    } catch (Exception e) {
      log.warn("The certificate ends at {} and could not be renewed: {}", ends, e.toString());
    }
  }

  /** Gets a new certificate for a new key. The key never leaves this program. */
  public void renew() throws IOException {
    KeyPair key = PluginCertificates.newKey();
    RenewCertificateResponse answer =
        PluginHostServiceGrpc.newBlockingStub(muxon())
            .withDeadlineAfter(30, TimeUnit.SECONDS)
            .renewCertificate(
                RenewCertificateRequest.newBuilder()
                    .setCertificateRequest(
                        com.google.protobuf.ByteString.copyFrom(
                            PluginCertificates.request(settings.name, key)))
                    .build());
    PluginIdentity next =
        new PluginIdentity(
            PluginCertificates.certificate(answer.getCertificate()),
            key.getPrivate(),
            PluginCertificates.certificate(answer.getCaCertificate()));
    if (settings.store != null) {
      settings.store.save(next);
    }
    use(next);
    log.info("The certificate was renewed until {}", next.certificate().getNotAfter().toInstant());
  }

  /** The connection to Muxon. Ask for it before each call, because a renewal replaces it. */
  public ManagedChannel muxon() {
    ManagedChannel channel = muxon;
    if (channel == null) {
      throw new IllegalStateException("The address of Muxon is not set");
    }
    return channel;
  }

  public int port() {
    return port;
  }

  public PluginIdentity identity() {
    return identity;
  }

  @Override
  public void close() {
    renewals.shutdownNow();
    ManagedChannel channel = muxon;
    if (channel != null) {
      channel.shutdownNow();
    }
    stop(server);
  }

  private final class Capabilities
      extends PluginCapabilityServiceGrpc.PluginCapabilityServiceImplBase {

    private final List<String> services;

    Capabilities(List<String> services) {
      this.services =
          services.stream().map(name -> name.substring(name.lastIndexOf('.') + 1)).toList();
    }

    @Override
    public void checkHealth(HealthRequest request, StreamObserver<HealthResponse> answer) {
      String problem;
      try {
        problem = settings.problem.get();
      } catch (RuntimeException e) {
        problem = e.toString();
      }
      answer.onNext(
          HealthResponse.newBuilder()
              .setHealthy(problem == null)
              .setStatusMessage(problem == null ? "ok" : problem)
              .build());
      answer.onCompleted();
    }

    @Override
    public void describeCapabilities(
        DescribeRequest request, StreamObserver<CapabilityDescriptor> answer) {
      answer.onNext(
          CapabilityDescriptor.newBuilder()
              .addImplementedServices("PluginCapabilityService")
              .addAllImplementedServices(services)
              .setPluginId(settings.name)
              .setPluginVersion(settings.version)
              .setContractVersion(CONTRACT_VERSION)
              .build());
      answer.onCompleted();
    }
  }
}
