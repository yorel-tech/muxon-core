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
package com.yorel.muxon.services.capacity;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Amounts as people read them. */
public final class CapacityText {

  private static final int MB_PER_GB = 1024;

  private CapacityText() {}

  /** Never says more than there is. */
  public static String memory(double memoryMb) {
    return number(Math.max(0, memoryMb) / MB_PER_GB, RoundingMode.DOWN) + " GB of memory";
  }

  public static String cpus(double cpus) {
    String number = number(Math.max(0, cpus), RoundingMode.DOWN);
    return number + ("1".equals(number) ? " CPU" : " CPUs");
  }

  /** Never says less than is missing. */
  public static String missingMemory(double memoryMb) {
    return number(memoryMb / MB_PER_GB, RoundingMode.UP) + " GB of memory";
  }

  private static String number(double value, RoundingMode rounding) {
    // Without the noise of a sum of fractions.
    BigDecimal exact = BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP);
    return exact.setScale(2, rounding).stripTrailingZeros().toPlainString();
  }
}
