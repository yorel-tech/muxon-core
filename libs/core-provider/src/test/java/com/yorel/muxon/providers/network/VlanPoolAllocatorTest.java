/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

package com.yorel.muxon.providers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class VlanPoolAllocatorTest {

  @Test
  void picksLowestFreeTag() {
    assertEquals(100, VlanPoolAllocator.nextAvailable(100, 399, List.of(), List.of()));
  }

  @Test
  void skipsReservedAndExcludedTags() {
    assertEquals(
        103,
        VlanPoolAllocator.nextAvailable(100, 399, List.of(102), List.of(100, 101)));
  }

  @Test
  void neverAllocatesReservedStandardTags() {
    assertEquals(2, VlanPoolAllocator.nextAvailable(1, 5, List.of(), List.of()));
    IllegalStateException exhausted =
        assertThrows(
            IllegalStateException.class,
            () -> VlanPoolAllocator.nextAvailable(4095, 4095, List.of(), List.of()));
    assertTrue(exhausted.getMessage().contains("4095"));
  }

  @Test
  void exhaustionNamesThePool() {
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> VlanPoolAllocator.nextAvailable(10, 11, List.of(10), List.of(11)));
    assertTrue(failure.getMessage().contains("exhausted"));
    assertTrue(failure.getMessage().contains("10-11"));
  }
}
