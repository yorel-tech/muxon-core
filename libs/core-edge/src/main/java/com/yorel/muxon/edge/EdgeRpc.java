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

import io.grpc.MethodDescriptor;

/** gRPC method descriptors for {@code muxon.edge.v1.EdgeAgent}. */
public final class EdgeRpc {

  public static final String SERVICE = "muxon.edge.v1.EdgeAgent";

  public static final MethodDescriptor<byte[], byte[]> HEALTH = method("Health");
  public static final MethodDescriptor<byte[], byte[]> VALIDATE = method("Validate");
  public static final MethodDescriptor<byte[], byte[]> APPLY = method("ApplyGeneration");
  public static final MethodDescriptor<byte[], byte[]> OBSERVE = method("Observe");
  public static final MethodDescriptor<byte[], byte[]> ROLLBACK = method("Rollback");
  public static final MethodDescriptor<byte[], byte[]> TUNNELS = method("ObserveTunnels");

  private EdgeRpc() {}

  private static MethodDescriptor<byte[], byte[]> method(String name) {
    return MethodDescriptor.<byte[], byte[]>newBuilder()
        .setType(MethodDescriptor.MethodType.UNARY)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
        .setRequestMarshaller(EdgeProtoCodec.BYTES)
        .setResponseMarshaller(EdgeProtoCodec.BYTES)
        .build();
  }
}
