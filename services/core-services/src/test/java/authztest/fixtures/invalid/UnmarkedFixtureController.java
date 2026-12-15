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
package authztest.fixtures.invalid;

import com.yorel.muxon.auth.AuthenticatedOnly;
import com.yorel.muxon.auth.RequiresPermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Test fixture that must fail startup validation. */
@RestController
@AuthenticatedOnly
public class UnmarkedFixtureController {

  /** Inherits the class-level marker: valid. */
  @GetMapping("/api/v1/invalid/inherits")
  public String inherits() {
    return "ok";
  }

  /** Method marker replaces the class marker, but the action does not exist. */
  @GetMapping("/api/v1/invalid/unknown")
  @RequiresPermission("vm:teleport")
  public String unknownAction() {
    return "ok";
  }
}
