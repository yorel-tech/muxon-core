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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class UploadStreamTest {

  @Test
  void reportsTheBytesSentAfterEachChunk() throws IOException {
    byte[] file = new byte[10];
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    List<Long> sent = new ArrayList<>();

    ProxmoxStorageUploader.copyStream(new ByteArrayInputStream(file), out, 4, sent::add);

    assertEquals(List.of(4L, 8L, 10L), sent);
    assertArrayEquals(file, out.toByteArray());
  }
}
