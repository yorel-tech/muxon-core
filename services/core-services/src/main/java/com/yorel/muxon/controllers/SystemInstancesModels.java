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
package com.yorel.muxon.controllers;

import com.yorel.muxon.api.model.DatabaseCopies;
import com.yorel.muxon.api.model.DatabaseReplica;
import com.yorel.muxon.api.model.ServiceCopies;
import com.yorel.muxon.api.model.ServiceInstance;
import com.yorel.muxon.api.model.SystemInstances;
import com.yorel.muxon.services.instances.PlatformInstances;
import java.time.ZoneOffset;

/** The copies of Muxon as the API shows them. */
final class SystemInstancesModels {

  private SystemInstancesModels() {}

  static SystemInstances toApi(PlatformInstances instances) {
    var api = new SystemInstances();
    api.setRedundancy(SystemInstances.RedundancyEnum.fromValue(instances.redundancy().name()));
    api.setServices(
        instances.services().stream()
            .map(s -> new ServiceCopies(s.name(), s.expected(), s.running()))
            .toList());
    api.setInstances(instances.copies().stream().map(SystemInstancesModels::toApi).toList());
    var database = instances.database();
    api.setDatabase(
        new DatabaseCopies(
            database.expected(),
            database.running(),
            database.readable(),
            database.replicas().stream().map(SystemInstancesModels::toApi).toList()));
    return api;
  }

  private static ServiceInstance toApi(PlatformInstances.Copy copy) {
    return new ServiceInstance(
        copy.id(),
        copy.service(),
        copy.name(),
        copy.server(),
        copy.version(),
        copy.startedAt().atOffset(ZoneOffset.UTC),
        copy.lastSeenAt().atOffset(ZoneOffset.UTC),
        copy.missing() ? ServiceInstance.StateEnum.MISSING : ServiceInstance.StateEnum.RUNNING);
  }

  private static DatabaseReplica toApi(PlatformInstances.Replica replica) {
    var api = new DatabaseReplica(replica.name());
    api.setState(replica.state());
    api.setSync(replica.sync());
    api.setLagBytes(replica.lagBytes());
    return api;
  }
}
