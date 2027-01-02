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
package com.yorel.muxon.sample;

import java.time.Duration;

/** Lets tests break the plugin in the ways in which a real one can break. */
public class Faults {

  /** Wait so long before each answer to a check or a request to the API. */
  public volatile Duration delay = Duration.ZERO;

  /** Answer checks with a value that does not exist, and the API with a web page. */
  public volatile boolean wrongAnswers;

  /** Fail every check and every request to the API. */
  public volatile boolean failing;

  /** Report this as the reason why the plugin does not work. */
  public volatile String unhealthy;

  void apply() {
    try {
      Thread.sleep(delay);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (failing) {
      throw new IllegalStateException("The sample was told to fail");
    }
  }
}
