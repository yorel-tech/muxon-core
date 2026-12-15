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

import java.util.Map;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Builds the Spring MVC handler mappings of every controller under a package without starting the
 * application: controllers are registered as lazy bean definitions and never instantiated.
 */
public final class HandlerMappingScanner {

  private HandlerMappingScanner() {}

  public static Map<RequestMappingInfo, HandlerMethod> scan(String basePackage) {
    GenericApplicationContext context = context(basePackage);
    context.refresh();
    try {
      return Map.copyOf(context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods());
    } finally {
      context.close();
    }
  }

  /**
   * Returns an unrefreshed context holding lazy definitions of every controller under {@code
   * basePackage} and a {@link RequestMappingHandlerMapping}. Callers may register more beans before
   * refreshing it.
   */
  public static GenericApplicationContext context(String basePackage) {
    ClassPathScanningCandidateComponentProvider provider =
        new ClassPathScanningCandidateComponentProvider(false);
    provider.addIncludeFilter(new AnnotationTypeFilter(Controller.class));

    GenericApplicationContext context = new GenericApplicationContext();
    provider
        .findCandidateComponents(basePackage)
        .forEach(
            candidate -> {
              RootBeanDefinition definition = new RootBeanDefinition();
              definition.setBeanClassName(candidate.getBeanClassName());
              definition.setLazyInit(true);
              context.registerBeanDefinition(candidate.getBeanClassName(), definition);
            });
    context.registerBean(RequestMappingHandlerMapping.class);
    return context;
  }
}
