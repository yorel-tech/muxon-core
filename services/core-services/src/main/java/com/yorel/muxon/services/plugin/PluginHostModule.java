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

import io.grpc.BindableService;

/**
 * A gRPC service that plugins can call. An edition adds one by declaring a bean. {@link
 * PluginCaller#current()} says which plugin calls.
 */
public interface PluginHostModule extends BindableService {

  /**
   * The capability type that a plugin needs for every method of this service, or null when all
   * active plugins may call it.
   */
  String capability();
}
