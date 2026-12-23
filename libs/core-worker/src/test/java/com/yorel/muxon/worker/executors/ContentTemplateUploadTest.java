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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContentTemplateUploadTest {

  @TempDir Path dir;

  @Test
  void templateUploadsItsDisksRatherThanItsDescriptor() throws IOException {
    Path descriptor = Files.writeString(dir.resolve("template.json"), "{}");
    Path disks = Files.createDirectory(dir.resolve("disks"));
    Path second = Files.writeString(disks.resolve("disk-1.qcow2"), "b");
    Path first = Files.writeString(disks.resolve("disk-0.qcow2"), "a");

    assertEquals(
        List.of(first, second), ContentTaskExecutor.filesToUpload("vm_template", descriptor));
  }

  @Test
  void otherContentUploadsItself() throws IOException {
    Path iso = dir.resolve("installer.iso");

    assertEquals(List.of(iso), ContentTaskExecutor.filesToUpload("iso", iso));
  }

  @Test
  void templateWithoutDisksFails() {
    assertThrows(
        IOException.class,
        () -> ContentTaskExecutor.filesToUpload("vm_template", dir.resolve("template.json")));
  }
}
