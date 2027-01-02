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

import com.google.protobuf.ByteString;
import com.yorel.muxon.grpc.plugin.v1.ApiRequest;
import com.yorel.muxon.grpc.plugin.v1.ApiResponse;
import com.yorel.muxon.grpc.plugin.v1.PluginApiServiceGrpc;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/** Serves the routes of a plugin. Muxon has already checked the user, tenant and permission. */
public final class PluginApi extends PluginApiServiceGrpc.PluginApiServiceImplBase {

  private final Map<String, Function<ApiRequest, ApiResponse>> routes = new HashMap<>();

  /**
   * @param scope {@code SYSTEM} or {@code TENANT}, as in the manifest
   * @param path as in the manifest, for example {@code /items/{id}}
   */
  public PluginApi on(
      String scope, String method, String path, Function<ApiRequest, ApiResponse> handler) {
    if (routes.put(scope + " " + method + " " + path, handler) != null) {
      throw new IllegalArgumentException(scope + " " + method + " " + path + " exists already");
    }
    return this;
  }

  public static ApiResponse json(int status, String json) {
    return ApiResponse.newBuilder()
        .setStatus(status)
        .setContentType("application/json")
        .setBody(ByteString.copyFromUtf8(json))
        .build();
  }

  public static ApiResponse file(String contentType, String fileName, byte[] content) {
    return ApiResponse.newBuilder()
        .setStatus(200)
        .setContentType(contentType)
        .setFileName(fileName)
        .setBody(ByteString.copyFrom(content))
        .build();
  }

  @Override
  public void handle(ApiRequest request, StreamObserver<ApiResponse> answer) {
    String scope = request.getTenantId().isEmpty() ? "SYSTEM" : "TENANT";
    Function<ApiRequest, ApiResponse> handler =
        routes.get(scope + " " + request.getMethod() + " " + request.getRoute());
    if (handler == null) {
      answer.onError(Status.UNIMPLEMENTED.withDescription(request.getRoute()).asRuntimeException());
      return;
    }
    ApiResponse response;
    try {
      response = handler.apply(request);
    } catch (RuntimeException e) {
      answer.onError(Status.INTERNAL.withCause(e).asRuntimeException());
      return;
    }
    answer.onNext(response);
    answer.onCompleted();
  }
}
