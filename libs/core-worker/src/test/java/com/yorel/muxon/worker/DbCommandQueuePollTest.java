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
package com.yorel.muxon.worker;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.yorel.muxon.api.enums.QueueCategory;
import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.queue.DbCommandQueue;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import org.junit.jupiter.api.Test;

class DbCommandQueuePollTest {

  @Test
  void claimsOnlyCommandsAndLeavesEventsAlone() {
    QueueEntryRepository repository = mock(QueueEntryRepository.class);

    new DbCommandQueue(repository).pollCommands(EntityType.CONTENT_LIBRARY, 5);

    verify(repository)
        .findPendingByEntityTypeForUpdate(
            eq(com.yorel.muxon.api.enums.EntityType.CONTENT_LIBRARY),
            eq(QueueCategory.COMMAND),
            eq(QueueStatus.PENDING),
            any());
  }
}
