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
package com.yorel.muxon.providers.libvirt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LibvirtTemplateDiskTest {

  @TempDir Path dir;

  @Test
  void diskGrowsToTheRequestedSizeButNeverBelowTheImage() throws Exception {
    assumeTrue(qemuImg("--version"), "qemu-img is not installed");
    Path image = dir.resolve("image.qcow2");
    assertTrue(qemuImg("create", "-f", "qcow2", image.toString(), "1G"));

    assertEquals(4096, createdSizeMb(image, "larger", 4096));
    assertEquals(1024, createdSizeMb(image, "smaller", 512));
    assertEquals(1024, createdSizeMb(image, "unset", 0));
  }

  private long createdSizeMb(Path image, String name, long requestedMb) throws Exception {
    Path disk = dir.resolve(name + ".qcow2");
    assertTrue(
        LibvirtVmProvider.runQemuImgCreateBacking(image.toString(), disk.toString(), requestedMb));
    return ByteBuffer.wrap(Files.readAllBytes(disk)).getLong(24) / (1024 * 1024);
  }

  private static boolean qemuImg(String... args) throws InterruptedException {
    String[] command = new String[args.length + 1];
    command[0] = "qemu-img";
    System.arraycopy(args, 0, command, 1, args.length);
    try {
      return new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start()
              .waitFor()
          == 0;
    } catch (IOException e) {
      return false;
    }
  }
}
