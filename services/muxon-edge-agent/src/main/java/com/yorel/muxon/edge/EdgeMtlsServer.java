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

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;

/**
 * mTLS gRPC listener. Client certificates must chain to the configured trust store; the common name
 * is then checked against the agent allowlist before any generation is applied.
 */
public final class EdgeMtlsServer implements AutoCloseable {

  public static final Context.Key<String> CALLER = Context.key("muxon-edge-caller");

  private final Server server;

  private EdgeMtlsServer(Server server) {
    this.server = server;
  }

  public int port() {
    return server.getPort();
  }

  /** Listens on the loopback address only. */
  public static EdgeMtlsServer start(
      int port,
      javax.net.ssl.KeyManagerFactory serverKeys,
      javax.net.ssl.TrustManagerFactory clientTrust,
      EdgeAgentService service)
      throws Exception {
    return start(new InetSocketAddress("127.0.0.1", port), serverKeys, clientTrust, service);
  }

  public static EdgeMtlsServer start(
      InetSocketAddress address,
      javax.net.ssl.KeyManagerFactory serverKeys,
      javax.net.ssl.TrustManagerFactory clientTrust,
      EdgeAgentService service)
      throws Exception {
    var ssl =
        GrpcSslContexts.configure(
                SslContextBuilder.forServer(serverKeys)
                    .trustManager(clientTrust)
                    .clientAuth(ClientAuth.REQUIRE))
            .build();
    ServerServiceDefinition definition =
        ServerServiceDefinition.builder(EdgeRpc.SERVICE)
            .addMethod(EdgeRpc.HEALTH, unary(request -> health(service)))
            .addMethod(EdgeRpc.VALIDATE, unary(request -> validate(service, request)))
            .addMethod(EdgeRpc.APPLY, unary(request -> apply(service, request)))
            .addMethod(EdgeRpc.OBSERVE, unary(request -> observe(service, request)))
            .addMethod(EdgeRpc.TUNNELS, unary(request -> tunnels(service)))
            .addMethod(EdgeRpc.ROLLBACK, unary(request -> rollback(service, request)))
            .build();
    Server grpc =
        NettyServerBuilder.forAddress(address)
            .sslContext(ssl)
            .addService(ServerInterceptors.intercept(definition, new IdentityInterceptor()))
            .build()
            .start();
    return new EdgeMtlsServer(grpc);
  }

  private static io.grpc.ServerCallHandler<byte[], byte[]> unary(
      java.util.function.Function<byte[], byte[]> body) {
    return ServerCalls.asyncUnaryCall(
        (byte[] request, StreamObserver<byte[]> observer) -> {
          try {
            observer.onNext(body.apply(request));
            observer.onCompleted();
          } catch (io.grpc.StatusRuntimeException error) {
            observer.onError(error);
          } catch (RuntimeException error) {
            observer.onError(
                Status.INTERNAL.withDescription(error.getMessage()).asRuntimeException());
          }
        });
  }

  @Override
  public void close() {
    server.shutdownNow();
  }

  private static byte[] health(EdgeAgentService service) {
    return guard(() -> EdgeProtoCodec.healthResponse(service.health(CALLER.get())));
  }

  private static byte[] validate(EdgeAgentService service, byte[] request) {
    return guard(
        () -> {
          try {
            service.validate(CALLER.get(), EdgeJson.state(EdgeProtoCodec.readString(request, 1)));
            return EdgeProtoCodec.validateResponse(true, "");
          } catch (EdgeAgentException e) {
            if (e.reason() == EdgeAgentException.Reason.UNTRUSTED) {
              throw e;
            }
            return EdgeProtoCodec.validateResponse(false, e.getMessage());
          }
        });
  }

  private static byte[] apply(EdgeAgentService service, byte[] request) {
    return guard(
        () ->
            EdgeProtoCodec.applyResponse(
                EdgeJson.result(
                    service.apply(
                        CALLER.get(), EdgeJson.state(EdgeProtoCodec.readString(request, 1))))));
  }

  private static byte[] observe(EdgeAgentService service, byte[] request) {
    return guard(
        () -> {
          String vpc = EdgeProtoCodec.readString(request, 1);
          long generation = service.observe(CALLER.get(), java.util.UUID.fromString(vpc));
          return EdgeProtoCodec.observeResponse(generation);
        });
  }

  private static byte[] tunnels(EdgeAgentService service) {
    return guard(
        () ->
            EdgeProtoCodec.observeTunnelsResponse(
                EdgeJson.tunnels(service.observeTunnels(CALLER.get()))));
  }

  private static byte[] rollback(EdgeAgentService service, byte[] request) {
    return guard(
        () -> {
          String vpc = EdgeProtoCodec.readString(request, 1);
          return EdgeProtoCodec.rollbackResponse(
              EdgeJson.result(service.rollback(CALLER.get(), java.util.UUID.fromString(vpc))));
        });
  }

  private static byte[] guard(java.util.function.Supplier<byte[]> body) {
    try {
      return body.get();
    } catch (EdgeAgentException e) {
      Status status =
          switch (e.reason()) {
            case UNTRUSTED -> Status.PERMISSION_DENIED;
            case APPLY_FAILED -> Status.ABORTED;
            default -> Status.FAILED_PRECONDITION;
          };
      throw status.withDescription(e.getMessage()).asRuntimeException();
    }
  }

  private static final class IdentityInterceptor implements ServerInterceptor {
    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      String commonName = callerName(call);
      if (commonName == null) {
        call.close(
            Status.PERMISSION_DENIED.withDescription("client certificate required"),
            new Metadata());
        return new ServerCall.Listener<>() {};
      }
      Context context = Context.current().withValue(CALLER, commonName);
      return Contexts.interceptCall(context, call, headers, next);
    }

    private static String callerName(ServerCall<?, ?> call) {
      SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
      if (session == null) {
        return null;
      }
      try {
        java.security.cert.Certificate[] chain = session.getPeerCertificates();
        if (chain.length == 0 || !(chain[0] instanceof X509Certificate certificate)) {
          return null;
        }
        return EdgeIdentityGate.commonName(certificate);
      } catch (SSLPeerUnverifiedException e) {
        return null;
      }
    }
  }
}
