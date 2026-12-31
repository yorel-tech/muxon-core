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
package com.yorel.muxon.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.grpc.workflow.v1.DeleteVMRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class RepeatableCallsTest {

  /** The answers to give, in order; after the last one, calls succeed. */
  private final List<Status> failures = new ArrayList<>();

  private final List<String> requestIds = new CopyOnWriteArrayList<>();
  private volatile long secondsLeft;
  private Server server;
  private ManagedChannel channel;
  private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow;

  @BeforeEach
  void start() throws Exception {
    server =
        NettyServerBuilder.forPort(0)
            .addService(
                new VMWorkflowServiceGrpc.VMWorkflowServiceImplBase() {
                  @Override
                  public void deleteVM(
                      DeleteVMRequest request, StreamObserver<JobResponse> answer) {
                    secondsLeft = Context.current().getDeadline().timeRemaining(TimeUnit.SECONDS);
                    if (requestIds.size() <= failures.size()) {
                      answer.onError(failures.get(requestIds.size() - 1).asRuntimeException());
                      return;
                    }
                    answer.onNext(JobResponse.newBuilder().setJobId("job").build());
                    answer.onCompleted();
                  }
                })
            .intercept(
                new ServerInterceptor() {
                  @Override
                  public <Q, A> ServerCall.Listener<Q> interceptCall(
                      ServerCall<Q, A> call, Metadata headers, ServerCallHandler<Q, A> next) {
                    requestIds.add(headers.get(RepeatableCalls.REQUEST_ID));
                    return next.startCall(call, headers);
                  }
                })
            .build()
            .start();
    var builder =
        NettyChannelBuilder.forAddress("127.0.0.1", server.getPort())
            .usePlaintext()
            .intercept(new RepeatableCalls());
    RepeatableCalls.configure(builder);
    channel = builder.build();
    workflow = VMWorkflowServiceGrpc.newBlockingStub(channel);
  }

  @AfterEach
  void stop() {
    channel.shutdownNow();
    server.shutdownNow();
  }

  private String delete() {
    return workflow.deleteVM(DeleteVMRequest.getDefaultInstance()).getJobId();
  }

  @Test
  void anUnreachableOrchestratorIsAskedAgainWithTheSameId() {
    failures.addAll(List.of(Status.UNAVAILABLE, Status.UNAVAILABLE));

    assertEquals("job", delete());

    assertEquals(3, requestIds.size());
    assertEquals(1, requestIds.stream().distinct().count());
  }

  @Test
  void eachRequestHasItsOwnId() {
    delete();
    delete();

    assertEquals(2, requestIds.stream().distinct().count());
    assertTrue(secondsLeft > 0 && secondsLeft <= 30, "a call does not wait forever");
  }

  @Test
  void aRefusedRequestIsNotRepeated() {
    failures.add(Status.INVALID_ARGUMENT);

    assertThrows(StatusRuntimeException.class, this::delete);

    assertEquals(1, requestIds.size());
  }
}
