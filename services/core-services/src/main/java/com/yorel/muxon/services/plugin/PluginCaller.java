/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import io.grpc.Context;

/** The plugin that made the current call. */
public final class PluginCaller {

  static final Context.Key<ActivePlugin> KEY = Context.key("plugin");

  private PluginCaller() {}

  public static ActivePlugin current() {
    ActivePlugin plugin = KEY.get();
    if (plugin == null) {
      throw new IllegalStateException("This is not a call of a plugin");
    }
    return plugin;
  }
}
