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
package com.yorel.muxon.security;

import com.yorel.muxon.auth.AuthorizationMarkers;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationContext;
import org.springframework.http.server.PathContainer;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Matches requests that map to a handler marked {@link com.yorel.muxon.auth.PublicEndpoint}, so the
 * security filter chain's {@code permitAll} list is derived from the annotations and cannot drift
 * from them.
 *
 * <p>The handler mappings are read lazily on the first request, which avoids a bean cycle between
 * the security configuration and Spring MVC.
 */
public class PublicEndpointRequestMatcher implements RequestMatcher {

  private record Route(Set<String> methods, PathPattern pattern) {

    boolean matches(String method, PathContainer path) {
      return (methods.isEmpty() || methods.contains(method)) && pattern.matches(path);
    }
  }

  private final ApplicationContext context;
  private volatile List<Route> routes;

  public PublicEndpointRequestMatcher(ApplicationContext context) {
    this.context = context;
  }

  @Override
  public boolean matches(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String contextPath = request.getContextPath();
    if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
      uri = uri.substring(contextPath.length());
    }
    PathContainer path = PathContainer.parsePath(uri);
    String method = request.getMethod();
    for (Route route : routes()) {
      if (route.matches(method, path)) {
        return true;
      }
    }
    return false;
  }

  /** Path patterns of all public handlers, for logging and tests. */
  public List<String> publicPatterns() {
    return routes().stream().map(r -> r.methods() + " " + r.pattern().getPatternString()).toList();
  }

  private List<Route> routes() {
    List<Route> local = routes;
    if (local == null) {
      synchronized (this) {
        local = routes;
        if (local == null) {
          local = load();
          routes = local;
        }
      }
    }
    return local;
  }

  private List<Route> load() {
    List<Route> out = new ArrayList<>();
    PathPatternParser parser = PathPatternParser.defaultInstance;
    for (RequestMappingHandlerMapping mapping :
        context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
      mapping
          .getHandlerMethods()
          .forEach(
              (info, handler) -> {
                if (!AuthorizationMarkers.isPublic(handler)) {
                  return;
                }
                Set<String> methods =
                    info.getMethodsCondition().getMethods().stream()
                        .map(RequestMethod::name)
                        .collect(Collectors.toUnmodifiableSet());
                for (String pattern : info.getPatternValues()) {
                  out.add(new Route(methods, parser.parse(pattern)));
                }
              });
    }
    return List.copyOf(out);
  }
}
