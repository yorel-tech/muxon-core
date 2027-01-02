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
package com.yorel.muxon.controllers;

import com.yorel.muxon.auth.AuthenticatedOnly;
import com.yorel.muxon.auth.PublicEndpoint;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.services.plugin.UiExtensionService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The pages of plugins in the console. */
@RestController
@RequestMapping("/api/v1/ui")
public class UiExtensionsController {

  private final UiExtensionService extensions;

  public UiExtensionsController(UiExtensionService extensions) {
    this.extensions = extensions;
  }

  /**
   * @param tenantId for the tenant portal. Without it, the pages of the system portal.
   */
  @GetMapping("/extensions")
  @AuthenticatedOnly
  public ResponseEntity<Map<String, List<UiExtensionService.UiModuleEntry>>> listUiExtensions(
      @RequestParam(required = false) UUID tenantId, @AuthenticationPrincipal UserPrincipal user) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(Map.of("modules", extensions.list(user, tenantId)));
  }

  /**
   * Public, because a browser sends no token when it imports a module. The code contains no data,
   * and its address only follows from the code.
   */
  @GetMapping("/modules/{hash:[0-9a-f]{64}}.js")
  @PublicEndpoint
  public ResponseEntity<byte[]> moduleCode(@PathVariable String hash) {
    return extensions
        .code(hash)
        .map(
            code ->
                ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/javascript;charset=UTF-8"))
                    .cacheControl(
                        CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(code))
        .orElse(ResponseEntity.notFound().build());
  }
}
