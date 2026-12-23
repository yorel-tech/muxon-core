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
package com.yorel.muxon.controllers;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;

import jakarta.validation.Validation;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RestController;

/**
 * A controller that declares other parameter constraints than the API interface it implements
 * starts fine, but every one of its endpoints then answers 500.
 */
class ControllerConstraintDeclarationTest {

  @Test
  void controllersDeclareTheSameConstraintsAsTheirApi() {
    var scanner = new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
    List<String> controllers =
        scanner.findCandidateComponents("com.yorel.muxon").stream()
            .map(d -> d.getBeanClassName())
            .toList();
    assertFalse(controllers.isEmpty());

    try (var factory = Validation.buildDefaultValidatorFactory()) {
      var validator = factory.getValidator();
      assertAll(
          controllers.stream()
              .map(
                  controller ->
                      () ->
                          assertDoesNotThrow(
                              () -> validator.getConstraintsForClass(Class.forName(controller)),
                              controller)));
    }
  }
}
