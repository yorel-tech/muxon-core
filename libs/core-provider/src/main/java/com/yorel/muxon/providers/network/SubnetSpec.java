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
package com.yorel.muxon.providers.network;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Specification for creating a subnet segment on the provider underlay.
 *
 * @param providerId id of the provider record owning the segment (drives handle ownership)
 * @param vpcId id of the owning VPC (recorded in the provider ownership comment)
 * @param fabricConfig raw {@code fabric_network.config} map (zone/bridge details, MTU, address
 *     service); never carries credentials
 * @param eligibleNodeNames cluster nodes the segment must converge on; empty means all nodes
 * @param allocatedVlan bridge/VLAN tag already reserved for this subnet; null for SDN
 */
public record SubnetSpec(
    UUID subnetId,
    String name,
    String cidr,
    String gatewayIp,
    List<String> dnsServers,
    String fabricNetworkExternalId,
    String fabricNetworkType,
    UUID providerId,
    UUID vpcId,
    Map<String, Object> fabricConfig,
    List<String> eligibleNodeNames,
    Integer allocatedVlan) {}
