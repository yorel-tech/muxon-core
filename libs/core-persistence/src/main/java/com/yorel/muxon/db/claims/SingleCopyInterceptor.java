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
package com.yorel.muxon.db.claims;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.Optional;
import java.util.function.Supplier;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Runs a {@link SingleCopy} method under a claim on its name. */
final class SingleCopyInterceptor implements MethodInterceptor {

  private static final Logger log = LoggerFactory.getLogger(SingleCopyInterceptor.class);

  private final Supplier<ExclusiveWork> work;

  SingleCopyInterceptor(Supplier<ExclusiveWork> work) {
    this.work = work;
  }

  @Override
  public Object invoke(MethodInvocation invocation) throws Throwable {
    var method = invocation.getMethod();
    String name = "job:" + method.getDeclaringClass().getSimpleName() + "." + method.getName();
    Optional<ExclusiveWork.Claim> claim = work.get().tryClaim(name);
    if (claim.isEmpty()) {
      log.debug("Another copy runs {}", name);
      return null;
    }
    try (ExclusiveWork.Claim held = claim.get()) {
      return invocation.proceed();
    }
  }
}
