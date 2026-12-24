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
package com.yorel.muxon.proxmox;

import java.nio.ByteBuffer;

/** Builds empty qcow2 images, so that the tests need no image download and no qemu-img. */
final class EmptyQcow2 {

  private static final int CLUSTER_BITS = 16;
  private static final int CLUSTER = 1 << CLUSTER_BITS;
  private static final int HEADER_CLUSTERS = 4;

  private EmptyQcow2() {}

  /**
   * @param virtualSize disk size the guest sees, in bytes
   * @return a version 2 image of four clusters: header, refcount table, refcount block, L1 table
   */
  static byte[] ofSize(long virtualSize) {
    // One L1 entry points to an L2 table, which covers a cluster full of 8-byte entries.
    long bytesPerL1Entry = (CLUSTER / 8L) * CLUSTER;
    int l1Entries = Math.toIntExact((virtualSize + bytesPerL1Entry - 1) / bytesPerL1Entry);
    ByteBuffer image = ByteBuffer.allocate(HEADER_CLUSTERS * CLUSTER);
    image.put(new byte[] {'Q', 'F', 'I', (byte) 0xfb});
    image.putInt(2); // version
    image.putLong(0).putInt(0); // no backing file
    image.putInt(CLUSTER_BITS);
    image.putLong(virtualSize);
    image.putInt(0); // not encrypted
    image.putInt(l1Entries);
    image.putLong(3L * CLUSTER); // L1 table, all zero: nothing is allocated
    image.putLong(CLUSTER).putInt(1); // refcount table and its length in clusters
    image.putInt(0).putLong(0); // no snapshots
    image.putLong(CLUSTER, 2L * CLUSTER); // the only refcount block
    for (int i = 0; i < HEADER_CLUSTERS; i++) {
      image.putShort(2 * CLUSTER + i * Short.BYTES, (short) 1);
    }
    return image.array();
  }
}
