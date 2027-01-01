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

import com.yorel.muxon.providers.AttachedDevice;
import fr.freshperf.pve4j.entities.nodes.node.qemu.PveQemuCreateOptions;
import java.util.List;
import java.util.Map;

/** The options of a new VM with devices to pass through, for which PVE4J has no setting. */
final class QemuOptionsWithDevices extends PveQemuCreateOptions {

  private final List<AttachedDevice> devices;

  QemuOptionsWithDevices(List<AttachedDevice> devices) {
    this.devices = devices;
  }

  /** By mapping, because Proxmox lets only root name an address. */
  @Override
  public void populateParams(Map<String, Object> params) {
    super.populateParams(params);
    for (int i = 0; i < devices.size(); i++) {
      params.put("hostpci" + i, "mapping=" + devices.get(i).source() + ",pcie=1");
    }
  }
}
