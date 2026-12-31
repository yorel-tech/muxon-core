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
package com.yorel.muxon.worker.wiring;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Limits how many backups and restores run on one node at the same time, as builds are limited. */
@Component
public class NodeTransferSlots {

  private final NodeBuildSlots slots;

  public NodeTransferSlots(
      @Value("${muxon.worker.backups-per-node:1}") int perNode, ExclusiveWork work) {
    if (perNode < 1) {
      throw new IllegalArgumentException("muxon.worker.backups-per-node must be at least 1");
    }
    this.slots = new NodeBuildSlots(perNode, work);
  }

  public <T> T transfer(String node, Supplier<T> work) {
    return slots.build("backup:" + node, work);
  }
}
