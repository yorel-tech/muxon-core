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
package com.yorel.muxon.edge;

import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.ClientCalls;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

/** Blocking mTLS client for the edge agent RPCs. */
public final class EdgeAgentClient implements AutoCloseable {

  private static final int DEFAULT_DEADLINE_SECONDS = 30;

  private final ManagedChannel channel;
  private final int deadlineSeconds;

  public EdgeAgentClient(
      String host, int port, KeyManagerFactory clientKeys, TrustManagerFactory serverTrust)
      throws Exception {
    this(host, port, null, clientKeys, serverTrust, DEFAULT_DEADLINE_SECONDS);
  }

  /**
   * {@code agentIdentity} is the name the agent's certificate must carry. When it is null the
   * certificate must match {@code host}.
   */
  public EdgeAgentClient(
      String host,
      int port,
      String agentIdentity,
      KeyManagerFactory clientKeys,
      TrustManagerFactory serverTrust,
      int deadlineSeconds)
      throws Exception {
    var ssl =
        GrpcSslContexts.configure(
                SslContextBuilder.forClient().keyManager(clientKeys).trustManager(serverTrust))
            .build();
    NettyChannelBuilder builder = NettyChannelBuilder.forAddress(host, port).sslContext(ssl);
    if (agentIdentity != null) {
      builder.overrideAuthority(agentIdentity);
    }
    this.channel = builder.build();
    this.deadlineSeconds = deadlineSeconds;
  }

  public String health() {
    byte[] response = call(EdgeRpc.HEALTH, new byte[0]);
    return EdgeProtoCodec.readString(response, 1);
  }

  public boolean validate(String desiredJson) {
    byte[] response = call(EdgeRpc.VALIDATE, EdgeProtoCodec.validateRequest(desiredJson));
    return EdgeProtoCodec.readVarint(response, 1) == 1L;
  }

  public String apply(String desiredJson) {
    byte[] response = call(EdgeRpc.APPLY, EdgeProtoCodec.applyRequest(desiredJson));
    return EdgeProtoCodec.readString(response, 1);
  }

  public long observe(UUID vpcId) {
    byte[] response = call(EdgeRpc.OBSERVE, EdgeProtoCodec.observeRequest(vpcId.toString()));
    return EdgeProtoCodec.readVarint(response, 1);
  }

  /** JSON list of the live state of every tunnel on the agent. */
  public String observeTunnels() {
    return EdgeProtoCodec.readString(call(EdgeRpc.TUNNELS, new byte[0]), 1);
  }

  public String rollback(UUID vpcId) {
    byte[] response = call(EdgeRpc.ROLLBACK, EdgeProtoCodec.rollbackRequest(vpcId.toString()));
    return EdgeProtoCodec.readString(response, 1);
  }

  private byte[] call(io.grpc.MethodDescriptor<byte[], byte[]> method, byte[] request) {
    CallOptions options = CallOptions.DEFAULT.withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS);
    return ClientCalls.blockingUnaryCall(channel, method, options, request);
  }

  @Override
  public void close() {
    channel.shutdownNow();
    try {
      channel.awaitTermination(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
