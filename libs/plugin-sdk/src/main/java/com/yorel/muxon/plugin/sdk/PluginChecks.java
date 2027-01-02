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

import com.yorel.muxon.grpc.plugin.v1.CheckApprover;
import com.yorel.muxon.grpc.plugin.v1.CheckDecision;
import com.yorel.muxon.grpc.plugin.v1.CheckRequest;
import com.yorel.muxon.grpc.plugin.v1.CheckResponse;
import com.yorel.muxon.grpc.plugin.v1.PluginCheckServiceGrpc;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Answers Muxon about requests, by their kind. Muxon waits two seconds. An exception counts as no
 * answer, so throw one when the plugin cannot decide.
 */
public final class PluginChecks extends PluginCheckServiceGrpc.PluginCheckServiceImplBase {

  private final Map<String, Function<CheckRequest, CheckResponse>> kinds = new HashMap<>();

  public PluginChecks on(String kind, Function<CheckRequest, CheckResponse> check) {
    if (kinds.put(kind, check) != null) {
      throw new IllegalArgumentException(kind + " exists already");
    }
    return this;
  }

  public static CheckResponse allow() {
    return CheckResponse.newBuilder().setDecision(CheckDecision.ALLOW).build();
  }

  public static CheckResponse needsApproval(CheckApprover by, String code, String reason) {
    return CheckResponse.newBuilder()
        .setDecision(CheckDecision.NEEDS_APPROVAL)
        .setApprover(by)
        .setCode(code)
        .setReason(reason)
        .build();
  }

  public static CheckResponse refuse(String code, String reason) {
    return CheckResponse.newBuilder()
        .setDecision(CheckDecision.REFUSE)
        .setCode(code)
        .setReason(reason)
        .build();
  }

  @Override
  public void check(CheckRequest request, StreamObserver<CheckResponse> answer) {
    Function<CheckRequest, CheckResponse> check = kinds.get(request.getKind());
    if (check == null) {
      answer.onError(Status.UNIMPLEMENTED.withDescription(request.getKind()).asRuntimeException());
      return;
    }
    CheckResponse response;
    try {
      response = check.apply(request);
    } catch (RuntimeException e) {
      answer.onError(Status.INTERNAL.withCause(e).asRuntimeException());
      return;
    }
    answer.onNext(response);
    answer.onCompleted();
  }
}
