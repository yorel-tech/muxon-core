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
package com.yorel.muxon.providers;

/**
 * A device of the server that is passed through to a VM.
 *
 * @param typeName what Muxon calls the kind of device
 * @param source what the hypervisor calls it: a resource mapping on Proxmox, or {@code
 *     vendor:product} on libvirt. See {@link UsbSource} for USB
 * @param address the PCI address, or bus and port for USB, or null where the hypervisor picks the
 *     device
 * @param number which one it is among the devices of the VM on the same bus; null when it is being
 *     added and has none yet
 */
public record AttachedDevice(String typeName, String source, String address, Integer number) {

  public boolean isUsb() {
    return UsbSource.isUsb(source);
  }

  /** What the hypervisor calls it, for USB and PCI. */
  public String sourceName() {
    return UsbSource.name(source);
  }
}
