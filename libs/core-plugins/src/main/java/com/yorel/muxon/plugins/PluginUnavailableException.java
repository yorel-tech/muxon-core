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
package com.yorel.muxon.plugins;

/** A plugin did not answer: it is down, too slow, failed, or is not being called for a while. */
public class PluginUnavailableException extends RuntimeException {

  private final boolean answered;

  public PluginUnavailableException(String message) {
    super(message);
    this.answered = false;
  }

  PluginUnavailableException(String message, Throwable cause, boolean answered) {
    super(message, cause);
    this.answered = answered;
  }

  /** True when the plugin was reached and reported an error, so that it is not down. */
  public boolean answered() {
    return answered;
  }
}
