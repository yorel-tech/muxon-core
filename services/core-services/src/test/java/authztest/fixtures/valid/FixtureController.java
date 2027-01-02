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
package authztest.fixtures.valid;

import com.yorel.muxon.auth.AuthenticatedOnly;
import com.yorel.muxon.auth.PluginRoute;
import com.yorel.muxon.auth.PublicEndpoint;
import com.yorel.muxon.auth.RequiresAnyPermission;
import com.yorel.muxon.auth.RequiresPermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Test fixture with one handler per marker kind. */
@RestController
public class FixtureController {

  @GetMapping("/api/v1/fixture/public")
  @PublicEndpoint
  public String publicHandler() {
    return "ok";
  }

  @GetMapping("/api/v1/fixture/me")
  @AuthenticatedOnly
  public String authenticatedHandler() {
    return "ok";
  }

  @PostMapping("/api/v1/tenants/{tenantId}/fixture")
  @RequiresPermission("vpc:manage")
  public String tenantHandler() {
    return "ok";
  }

  @PostMapping("/api/v1/fixture/system")
  @RequiresAnyPermission({"datacenter:manage", "provider:manage"})
  public String systemHandler() {
    return "ok";
  }

  @GetMapping("/api/v1/fixture/unmarked")
  public String unmarkedHandler() {
    return "ok";
  }

  @GetMapping("/api/v1/fixture/twice")
  @PublicEndpoint
  @AuthenticatedOnly
  public String twiceMarkedHandler() {
    return "ok";
  }

  @GetMapping("/api/v1/fixture/plugin")
  @RequiresPermission("pod:read")
  public String pluginHandler() {
    return "ok";
  }

  @GetMapping("/api/v1/fixture/route")
  @PluginRoute
  public String pluginRouteHandler() {
    return "ok";
  }
}
