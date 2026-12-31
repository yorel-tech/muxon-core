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
package com.yorel.muxon.services.plugin;

import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.plugin.PluginLifecycleEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Spring events stay within a process, so the other copies and the orchestrators hear it here. */
@Component
public class PluginChangeAnnouncer {

  private final CacheChanges cacheChanges;

  public PluginChangeAnnouncer(CacheChanges cacheChanges) {
    this.cacheChanges = cacheChanges;
  }

  @EventListener
  public void onPluginChanged(PluginLifecycleEvent event) {
    cacheChanges.changedAll(CacheChanges.PLUGINS);
  }
}
