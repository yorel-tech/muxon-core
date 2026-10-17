/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

package com.yorel.muxon.worker.executors;

import java.util.List;
import java.util.UUID;

/**
 * Addresses already learned for security-group members. An empty list grants those members no
 * SG-to-SG access until a later discovery pass supplies an address.
 */
public interface SecurityGroupAddressSource {

  List<String> knownAddresses(UUID securityGroupId);
}
