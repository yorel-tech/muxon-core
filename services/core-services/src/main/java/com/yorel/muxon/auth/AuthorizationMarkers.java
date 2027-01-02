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
package com.yorel.muxon.auth;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;

/**
 * Resolves the authorization marker of a handler method.
 *
 * <p>Markers are looked up on the handler method (including the matching method of any implemented
 * interface, such as an OpenAPI-generated API interface) and, if none is found there, on the
 * controller class and its interfaces. A method-level marker therefore replaces a class-level one.
 * Exactly one marker must be present at the level that applies.
 */
public final class AuthorizationMarkers {

  /** Kind of authorization marker. */
  public enum Kind {
    PERMISSION,
    ANY_PERMISSION,
    AUTHENTICATED_ONLY,
    PLUGIN_ROUTE,
    PUBLIC
  }

  /**
   * Resolution result.
   *
   * @param markers markers found at the level that applies (empty if none)
   */
  public record Resolution(List<Marker> markers) {

    public boolean isValid() {
      return markers.size() == 1;
    }

    public Marker single() {
      if (!isValid()) {
        throw new IllegalStateException("Expected exactly one marker but found " + markers);
      }
      return markers.get(0);
    }
  }

  /**
   * One marker.
   *
   * @param kind marker kind
   * @param actions required actions (empty for authenticated-only and public markers)
   */
  public record Marker(Kind kind, List<String> actions) {}

  private AuthorizationMarkers() {}

  public static Resolution resolve(HandlerMethod handlerMethod) {
    List<Marker> onMethod = markersOn(handlerMethod.getMethod());
    if (!onMethod.isEmpty()) {
      return new Resolution(onMethod);
    }
    return new Resolution(markersOn(handlerMethod.getBeanType()));
  }

  /** True if the handler is explicitly marked {@link PublicEndpoint}. */
  public static boolean isPublic(HandlerMethod handlerMethod) {
    Resolution r = resolve(handlerMethod);
    return r.isValid() && r.single().kind() == Kind.PUBLIC;
  }

  /** True if the handler or its controller is annotated {@link AllowsTenantRoles}. */
  public static boolean allowsTenantRoles(HandlerMethod handlerMethod) {
    return find(handlerMethod.getMethod(), AllowsTenantRoles.class) != null
        || find(handlerMethod.getBeanType(), AllowsTenantRoles.class) != null;
  }

  private static List<Marker> markersOn(AnnotatedElement element) {
    List<Marker> out = new ArrayList<>();
    RequiresPermission single = find(element, RequiresPermission.class);
    if (single != null) {
      out.add(new Marker(Kind.PERMISSION, List.of(single.value())));
    }
    RequiresAnyPermission any = find(element, RequiresAnyPermission.class);
    if (any != null) {
      out.add(new Marker(Kind.ANY_PERMISSION, List.of(any.value())));
    }
    if (find(element, AuthenticatedOnly.class) != null) {
      out.add(new Marker(Kind.AUTHENTICATED_ONLY, List.of()));
    }
    if (find(element, PluginRoute.class) != null) {
      out.add(new Marker(Kind.PLUGIN_ROUTE, List.of()));
    }
    if (find(element, PublicEndpoint.class) != null) {
      out.add(new Marker(Kind.PUBLIC, List.of()));
    }
    return out;
  }

  private static <A extends Annotation> A find(AnnotatedElement element, Class<A> type) {
    // findMergedAnnotation searches interface methods / interfaces as well as the element itself.
    if (element instanceof Method || element instanceof Class<?>) {
      return AnnotatedElementUtils.findMergedAnnotation(element, type);
    }
    return null;
  }

  /** Short, readable handler name for logs and error messages. */
  public static String describe(HandlerMethod handlerMethod) {
    return handlerMethod.getBeanType().getSimpleName() + "#" + handlerMethod.getMethod().getName();
  }
}
