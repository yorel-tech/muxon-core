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
package com.yorel.muxon.web;

import jakarta.persistence.EntityManagerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Keeps one entity manager open for each web request, as Spring Boot does by default, except where
 * library files are uploaded or copied. An open entity manager holds a database connection from its
 * first query until the request ends, and these requests can take minutes or hours.
 */
@Configuration
public class OpenEntityManagerConfig {

  private static final String[] FILE_TRANSFERS = {
    "/api/v1/platform/content-libraries/*/items/*/uploads/**",
    "/api/v1/tenants/*/content-libraries/*/items/*/uploads/**",
    "/api/v1/platform/content-libraries/*/distributions/*/replicate",
    "/api/v1/tenants/*/content-libraries/*/distributions/*/replicate",
  };

  /** Replaces the interceptor that Spring Boot would register for every path. */
  @Bean
  OpenEntityManagerInViewInterceptor openEntityManagerInViewInterceptor(
      EntityManagerFactory entityManagerFactory) {
    OpenEntityManagerInViewInterceptor interceptor = new OpenEntityManagerInViewInterceptor();
    interceptor.setEntityManagerFactory(entityManagerFactory);
    return interceptor;
  }

  @Bean
  WebMvcConfigurer openEntityManagerInViewConfigurer(
      OpenEntityManagerInViewInterceptor interceptor) {
    return new WebMvcConfigurer() {
      @Override
      public void addInterceptors(InterceptorRegistry registry) {
        registry.addWebRequestInterceptor(interceptor).excludePathPatterns(FILE_TRANSFERS);
      }
    };
  }
}
