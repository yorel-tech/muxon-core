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
package com.yorel.muxon.web;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/** Looks up objects of a tenant by the IDs in an API path. */
@Component
public class TenantResources {

  static final String TENANT_ID = "tenantId";

  /**
   * An object below a tenant: the path variable with its ID, its entity, the attribute that leads
   * to its tenant, and the attributes that lead to the other objects a path can name.
   */
  enum Type {
    VPC("vpcId", "VPC", "VpcEntity", "tenant.id", Map.of()),
    SUBNET("subnetId", "Subnet", "SubnetEntity", "vpc.tenant.id", Map.of("vpcId", "vpc.id")),
    SUBNET_ACCESS(
        "rbacId",
        "Subnet access",
        "SubnetRbacEntity",
        "subnet.vpc.tenant.id",
        Map.of("vpcId", "subnet.vpc.id", "subnetId", "subnet.id")),
    PREFIX_DELEGATION(
        "delegationId",
        "Delegation",
        "IpamPrefixDelegationEntity",
        "subnet.vpc.tenant.id",
        Map.of("vpcId", "subnet.vpc.id", "subnetId", "subnet.id")),
    ROUTE_TABLE(
        "routeTableId",
        "Route table",
        "RouteTableEntity",
        "vpc.tenant.id",
        Map.of("vpcId", "vpc.id")),
    ROUTE_TABLE_ENTRY(
        "entryId",
        "Route table entry",
        "RouteTableEntryEntity",
        "routeTable.vpc.tenant.id",
        Map.of("vpcId", "routeTable.vpc.id", "routeTableId", "routeTable.id")),
    SECURITY_GROUP(
        "securityGroupId",
        "Security group",
        "SecurityGroupEntity",
        "vpc.tenant.id",
        Map.of("vpcId", "vpc.id")),
    SECURITY_GROUP_RULE(
        "ruleId",
        "Security group rule",
        "SecurityGroupRuleEntity",
        "securityGroup.vpc.tenant.id",
        Map.of("vpcId", "securityGroup.vpc.id", "securityGroupId", "securityGroup.id")),
    NAT_GATEWAY(
        "natGatewayId",
        "NAT gateway",
        "NatGatewayEntity",
        "vpc.tenant.id",
        Map.of("vpcId", "vpc.id")),
    VPN_TUNNEL(
        "vpnTunnelId", "VPN tunnel", "VpnTunnelEntity", "vpc.tenant.id", Map.of("vpcId", "vpc.id")),
    LOAD_BALANCER(
        "loadBalancerId",
        "Load balancer",
        "LoadBalancerEntity",
        "vpc.tenant.id",
        Map.of("vpcId", "vpc.id")),
    FLOATING_IP(
        "floatingIpId",
        "Floating IP",
        "FloatingIpEntity",
        "tenant.id",
        Map.of("datacenterId", "datacenter.id")),
    STACK(
        "stackId",
        "Stack",
        "StackEntity",
        "tenantDatacenterGrant.tenant.id",
        Map.of("datacenterId", "tenantDatacenterGrant.datacenter.id"));

    private final String variable;
    private final String label;
    private final String entity;
    private final String tenant;
    private final Map<String, String> parents;

    Type(String variable, String label, String entity, String tenant, Map<String, String> parents) {
      this.variable = variable;
      this.label = label;
      this.entity = entity;
      this.tenant = tenant;
      this.parents = parents;
    }

    String variable() {
      return variable;
    }

    String label() {
      return label;
    }
  }

  @PersistenceContext private EntityManager entityManager;

  /**
   * Whether the object exists in the tenant and in each parent that the path names.
   *
   * @param ids the ID for a path variable, or null when the path does not have it
   */
  public boolean exists(Type type, Function<String, UUID> ids) {
    Map<String, UUID> conditions = new LinkedHashMap<>();
    conditions.put("id", ids.apply(type.variable));
    conditions.put(type.tenant, ids.apply(TENANT_ID));
    type.parents.forEach(
        (variable, attribute) -> {
          UUID parent = ids.apply(variable);
          if (parent != null) {
            conditions.put(attribute, parent);
          }
        });

    StringBuilder jpql =
        new StringBuilder("SELECT COUNT(r) FROM ").append(type.entity).append(" r WHERE 1 = 1");
    int position = 0;
    for (String attribute : conditions.keySet()) {
      jpql.append(" AND r.").append(attribute).append(" = ?").append(++position);
    }
    TypedQuery<Long> query = entityManager.createQuery(jpql.toString(), Long.class);
    position = 0;
    for (UUID id : conditions.values()) {
      query.setParameter(++position, id);
    }
    return query.getSingleResult() > 0;
  }
}
