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
package com.yorel.muxon.plugins;

import com.yorel.muxon.plugin.sdk.PeerTrust;
import com.yorel.muxon.plugin.sdk.PluginCertificates;
import com.yorel.muxon.plugin.sdk.PluginIdentity;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ConnectivityState;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.MDC;

/**
 * Calls plugins over connections that are encrypted in both directions. Each kind of call to a
 * plugin has a circuit breaker of its own, so a slow report does not stop the checks.
 */
public class PluginConnections implements AutoCloseable {

  /**
   * What is called separately. {@link #SETUP} is for activation and health checks. It has no
   * circuit breaker, because nobody else waits for it, and because it finds out when a plugin is
   * back.
   */
  public enum Kind {
    SETUP,
    API,
    CHECK,
    RESOURCES
  }

  /** The plugin to call. */
  public record Target(UUID id, String name, String address) {}

  /**
   * @param tenantId may be null
   * @param operationId stays the same when a call is repeated. Null for a new one.
   */
  public record Context(String tenantId, String operationId) {
    public static final Context NONE = new Context(null, null);
  }

  /** One call with a blocking stub. */
  @FunctionalInterface
  public interface Call<T> {
    T on(Channel channel, Deadline deadline);
  }

  public static final int MAX_MESSAGE_BYTES = 11 * 1024 * 1024;

  private static final int DEFAULT_PORT = 9100;
  private static final Metadata.Key<String> PLUGIN = header("x-plugin-id");
  private static final Metadata.Key<String> TENANT = header("x-tenant-id");
  private static final Metadata.Key<String> OPERATION = header("x-operation-id");
  private static final Metadata.Key<String> TRACE = header("x-trace-id");

  private record Key(UUID plugin, Kind kind) {}

  private final PluginAuthority authority;
  private final int failures;
  private final Duration pause;
  private final Map<UUID, ManagedChannel> channels = new ConcurrentHashMap<>();
  private final Map<Key, CircuitBreaker> breakers = new ConcurrentHashMap<>();
  private volatile PluginIdentity own;

  public PluginConnections(PluginAuthority authority, int failures, Duration pause) {
    this.authority = authority;
    this.failures = failures;
    this.pause = pause;
  }

  private static Metadata.Key<String> header(String name) {
    return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
  }

  /**
   * @throws PluginUnavailableException when there is no answer within the time limit
   */
  public <T> T call(Target plugin, Kind kind, Duration timeLimit, Context context, Call<T> call) {
    CircuitBreaker breaker =
        kind == Kind.SETUP
            ? null
            : breakers.computeIfAbsent(
                new Key(plugin.id(), kind),
                key -> new CircuitBreaker(failures, pause, System::nanoTime));
    if (breaker != null && !breaker.allows()) {
      throw new PluginUnavailableException(
          "The plugin " + plugin.name() + " failed several times and is not called for a while");
    }
    if (kind == Kind.SETUP) {
      dropFailed(plugin.id());
    }
    try {
      T answer =
          call.on(
              ClientInterceptors.intercept(
                  channel(plugin),
                  MetadataUtils.newAttachHeadersInterceptor(headers(plugin, context))),
              Deadline.after(timeLimit.toMillis(), TimeUnit.MILLISECONDS));
      if (breaker != null) {
        breaker.succeeded();
      }
      return answer;
    } catch (RuntimeException e) {
      if (breaker != null) {
        breaker.failed();
      }
      throw new PluginUnavailableException(
          "The plugin " + plugin.name() + " " + reason(e, timeLimit), e, answered(e));
    }
  }

  private static boolean answered(RuntimeException e) {
    if (!(e instanceof StatusRuntimeException failure)) {
      return false;
    }
    Status.Code code = failure.getStatus().getCode();
    return code != Status.Code.UNAVAILABLE && code != Status.Code.DEADLINE_EXCEEDED;
  }

  private static String reason(RuntimeException e, Duration timeLimit) {
    if (!(e instanceof StatusRuntimeException failure)) {
      return "cannot be called: " + e.getMessage();
    }
    Status status = failure.getStatus();
    if (status.getCode() == Status.Code.DEADLINE_EXCEEDED) {
      return "did not answer within " + timeLimit.toMillis() / 1000.0 + " seconds";
    }
    Throwable cause = status.getCause();
    while (cause != null && cause.getCause() != null) {
      cause = cause.getCause();
    }
    String detail = cause != null ? cause.getMessage() : status.getDescription();
    return status.getCode() == Status.Code.UNAVAILABLE
        ? "cannot be reached" + (detail == null ? "" : ": " + detail)
        : "failed: " + status.getCode() + (detail == null ? "" : ", " + detail);
  }

  private static Metadata headers(Target plugin, Context context) {
    Metadata headers = new Metadata();
    headers.put(PLUGIN, plugin.id().toString());
    if (context.tenantId() != null) {
      headers.put(TENANT, context.tenantId());
    }
    headers.put(
        OPERATION,
        context.operationId() != null ? context.operationId() : UUID.randomUUID().toString());
    String trace = MDC.get("traceId");
    if (trace != null) {
      headers.put(TRACE, trace);
    }
    return headers;
  }

  /**
   * gRPC waits longer and longer before it tries a plugin again that it could not reach. An
   * administrator who started the plugin does not want to wait, and the health check ends the wait
   * for the other calls.
   */
  private void dropFailed(UUID plugin) {
    ManagedChannel known = channels.get(plugin);
    if (known != null
        && known.getState(false) == ConnectivityState.TRANSIENT_FAILURE
        && channels.remove(plugin, known)) {
      known.shutdown();
    }
  }

  private ManagedChannel channel(Target plugin) {
    return channels.computeIfAbsent(plugin.id(), id -> connect(plugin));
  }

  private ManagedChannel connect(Target plugin) {
    if (plugin.address() == null || plugin.address().isBlank()) {
      throw new IllegalStateException("its manifest has no address");
    }
    String address =
        plugin.address().matches(".*:\\d+")
            ? plugin.address()
            : plugin.address() + ":" + DEFAULT_PORT;
    PeerTrust onlyThisPlugin =
        new PeerTrust(
            authority.certificate(),
            c ->
                plugin.name().equals(PluginCertificates.nameIn(c))
                    && PluginAuthority.issuedAt(c) >= authority.validFrom(plugin.name()));
    return NettyChannelBuilder.forTarget("dns:///" + address)
        .sslContext(PluginCertificates.client(identity(), onlyThisPlugin))
        .overrideAuthority(PluginCertificates.hostOf(plugin.name()))
        .keepAliveTime(30, TimeUnit.SECONDS)
        .keepAliveTimeout(5, TimeUnit.SECONDS)
        .maxInboundMessageSize(MAX_MESSAGE_BYTES)
        .build();
  }

  /** The certificate that this copy of Muxon shows, as a client and as a server. */
  public PluginIdentity identity() {
    PluginIdentity known = own;
    if (known == null) {
      synchronized (this) {
        known = own;
        if (known == null) {
          known = authority.muxon();
          own = known;
        }
      }
    }
    return known;
  }

  /**
   * Connects anew for the next calls, so that a reset certificate or a changed address counts.
   * Calls that are running go on.
   */
  public void reconnect() {
    channels
        .keySet()
        .forEach(
            id -> {
              ManagedChannel old = channels.remove(id);
              if (old != null) {
                old.shutdown();
              }
            });
  }

  @Override
  public void close() {
    channels.values().forEach(ManagedChannel::shutdownNow);
    channels.clear();
  }
}
