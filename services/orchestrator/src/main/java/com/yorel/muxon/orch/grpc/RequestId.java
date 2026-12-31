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
package com.yorel.muxon.orch.grpc;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.stereotype.Component;

/** The ID that a caller gives a request. It stays the same when the caller repeats the request. */
@Component
@GlobalServerInterceptor
public class RequestId implements ServerInterceptor {

  private static final Metadata.Key<String> HEADER =
      Metadata.Key.of("muxon-request-id", Metadata.ASCII_STRING_MARSHALLER);
  private static final Context.Key<String> CURRENT = Context.key("muxon-request-id");

  /** The ID of the request that this thread answers, or null when the caller gave none. */
  public static String current() {
    return CURRENT.get();
  }

  /** The context in which a request with this ID is answered. */
  public static Context with(String id) {
    return Context.current().withValue(CURRENT, id);
  }

  @Override
  public <Q, A> ServerCall.Listener<Q> interceptCall(
      ServerCall<Q, A> call, Metadata headers, ServerCallHandler<Q, A> next) {
    return Contexts.interceptCall(with(headers.get(HEADER)), call, headers, next);
  }
}
