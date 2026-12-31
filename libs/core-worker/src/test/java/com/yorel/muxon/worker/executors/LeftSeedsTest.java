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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.lenient;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.VmRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/** Seeds can hold passwords, so none may stay on the disk of a worker that was replaced. */
@ExtendWith(MockitoExtension.class)
class LeftSeedsTest {

  @Mock VmRepository vms;
  @InjectMocks VmTaskExecutor executor;
  @TempDir Path folder;

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(executor, "seedStoragePath", folder.toString());
  }

  @Test
  void onlySeedsThatNoVmNeedsAreDeleted() throws IOException {
    Path building = seed(VmStatus.PENDING, null, null);
    Path customizing = seed(VmStatus.ACTIVE, "101", "/seeds/x.iso");
    seed(VmStatus.ACTIVE, "102", null);
    seed(VmStatus.DELETED, "103", "/seeds/y.iso");
    seed(VmStatus.ERROR, null, null);
    file(UUID.randomUUID() + ".iso", Duration.ofHours(1));
    Path recent = file(UUID.randomUUID() + ".iso", Duration.ofMinutes(1));
    Path foreign = file("debian.iso", Duration.ofHours(1));

    executor.resumeCustomizationMonitors();

    try (var left = Files.list(folder)) {
      assertEquals(
          Set.of(building, customizing, recent, foreign), left.collect(Collectors.toSet()));
    }
  }

  private Path seed(VmStatus status, String externalId, String seedPath) throws IOException {
    VmEntity vm = new VmEntity();
    vm.setId(UUID.randomUUID());
    vm.setStatus(status);
    vm.setExternalId(externalId);
    vm.setCustomizationSeedPath(seedPath);
    lenient().when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    return file(vm.getId() + ".iso", Duration.ofHours(1));
  }

  private Path file(String name, Duration age) throws IOException {
    Path file = Files.writeString(folder.resolve(name), "secret");
    Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(age)));
    return file;
  }
}
