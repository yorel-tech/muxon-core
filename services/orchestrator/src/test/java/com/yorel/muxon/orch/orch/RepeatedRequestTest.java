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
package com.yorel.muxon.orch.orch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.orch.grpc.RequestId;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** A caller that got no answer asks again, and gets the job of its first request. */
@ExtendWith(MockitoExtension.class)
class RepeatedRequestTest {

  @Mock JobRepository jobs;
  @Mock CommandQueue queue;
  @InjectMocks JobService service;

  private JobResponse create() {
    return service.createJob(
        JobType.VM_CREATE,
        EntityType.VM,
        UUID.randomUUID(),
        "trace",
        "VM_CREATE_COMMAND",
        Map.of());
  }

  private JobResponse createAs(String requestId) throws Exception {
    return RequestId.with(requestId).call(this::create);
  }

  private static JobEntity job() {
    JobEntity job = new JobEntity();
    job.setId(UUID.randomUUID());
    job.setStatus(JobStatus.PENDING);
    job.setJobType(JobType.VM_CREATE);
    job.setTargetEntityType(EntityType.VM);
    job.setTargetEntityId(UUID.randomUUID());
    job.setCorrelationId("trace");
    job.setProgressPercentage(0);
    job.setCreatedAt(java.time.Instant.now());
    return job;
  }

  @Test
  void aNewRequestIsStoredWithItsId() throws Exception {
    when(jobs.findByRequestId("a")).thenReturn(Optional.empty());
    when(jobs.save(any())).thenReturn(job());

    createAs("a");

    ArgumentCaptor<JobEntity> saved = ArgumentCaptor.forClass(JobEntity.class);
    var order = inOrder(jobs);
    order.verify(jobs).lockRequest("a");
    order.verify(jobs).findByRequestId("a");
    order.verify(jobs).save(saved.capture());
    assertEquals("a", saved.getValue().getRequestId());
    verify(queue).sendCommand(any());
  }

  @Test
  void aRepeatedRequestGetsTheFirstJobAndQueuesNothing() throws Exception {
    JobEntity first = job();
    when(jobs.findByRequestId("a")).thenReturn(Optional.of(first));

    assertEquals(first.getId().toString(), createAs("a").getJobId());

    verify(jobs, never()).save(any());
    verify(queue, never()).sendCommand(any());
  }

  @Test
  void aCallerWithoutIdsGetsANewJobEachTime() {
    when(jobs.save(any())).thenReturn(job());

    assertNull(RequestId.current());
    create();
    create();

    verify(jobs, never()).findByRequestId(any());
  }
}
