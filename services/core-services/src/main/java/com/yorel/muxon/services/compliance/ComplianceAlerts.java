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
package com.yorel.muxon.services.compliance;

import com.yorel.muxon.services.alerts.AlertCondition;
import com.yorel.muxon.services.alerts.AlertConditionSource;
import com.yorel.muxon.services.alerts.AlertRule;
import com.yorel.muxon.services.alerts.AlertSeverity;
import com.yorel.muxon.services.compliance.PlacementCompliance.Finding;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Finds VMs that have been breaking a rule that must always hold, for more than a moment. */
@Component
class ComplianceAlerts implements AlertConditionSource {

  /** Long enough for an administrator who moves several VMs one after the other. */
  static final Duration GRACE = Duration.ofMinutes(5);

  private final PlacementCompliance compliance;

  ComplianceAlerts(PlacementCompliance compliance) {
    this.compliance = compliance;
  }

  @Override
  public List<AlertCondition> current(Instant now) {
    List<AlertCondition> conditions = new ArrayList<>();
    for (UUID datacenterId : compliance.datacentersToCheck()) {
      Map<UUID, List<Finding>> byVm =
          compliance.check(datacenterId).stream()
              .filter(finding -> finding.broken().required())
              .filter(finding -> finding.known().since().isBefore(now.minus(GRACE)))
              .collect(
                  Collectors.groupingBy(
                      finding -> finding.vm().id(), LinkedHashMap::new, Collectors.toList()));
      byVm.values().forEach(findings -> conditions.add(condition(findings)));
    }
    return conditions;
  }

  private static AlertCondition condition(List<Finding> findings) {
    var vm = findings.getFirst().vm();
    return AlertCondition.of(
        AlertRule.PLACEMENT_RULE_BROKEN,
        AlertSeverity.WARNING,
        "VM",
        vm.id(),
        vm.name(),
        "VM %s is on server %s, which breaks %s"
            .formatted(
                vm.name(),
                vm.nodeName(),
                findings.stream()
                    .map(ComplianceAlerts::rule)
                    .collect(Collectors.joining(" and "))));
  }

  private static String rule(Finding finding) {
    String kind =
        switch (finding.broken().kind()) {
          case GROUP -> "the placement group";
          case POLICY -> "the policy";
          case CPU_TYPE -> "the CPU type";
        };
    return kind + " \"" + finding.broken().name() + "\"";
  }
}
