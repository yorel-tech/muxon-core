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
import com.yorel.muxon.grpc.plugin.v1.GetModuleCodeRequest;
import com.yorel.muxon.grpc.plugin.v1.GetModuleCodeResponse;
import com.yorel.muxon.grpc.plugin.v1.ListUiModulesRequest;
import com.yorel.muxon.grpc.plugin.v1.ListUiModulesResponse;
import com.yorel.muxon.grpc.plugin.v1.UiExtensionServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.UiModuleDefinition;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Hands the code of the plugin's pages to Muxon, which delivers it to browsers. */
public final class PluginPages extends UiExtensionServiceGrpc.UiExtensionServiceImplBase {

  private final Map<String, Supplier<byte[]>> modules = new LinkedHashMap<>();

  public PluginPages module(String id, Supplier<byte[]> code) {
    modules.put(id, code);
    return this;
  }

  @Override
  public void listUiModules(
      ListUiModulesRequest request, StreamObserver<ListUiModulesResponse> answer) {
    ListUiModulesResponse.Builder list = ListUiModulesResponse.newBuilder();
    modules.keySet().forEach(id -> list.addModules(UiModuleDefinition.newBuilder().setId(id)));
    answer.onNext(list.build());
    answer.onCompleted();
  }

  @Override
  public void getModuleCode(
      GetModuleCodeRequest request, StreamObserver<GetModuleCodeResponse> answer) {
    Supplier<byte[]> code = modules.get(request.getModuleId());
    if (code == null) {
      answer.onError(Status.NOT_FOUND.withDescription(request.getModuleId()).asRuntimeException());
      return;
    }
    answer.onNext(
        GetModuleCodeResponse.newBuilder().setCode(ByteString.copyFrom(code.get())).build());
    answer.onCompleted();
  }
}
