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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.autoproxy.DefaultAdvisorAutoProxyCreator;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class SingleCopyTest {

  static class Job {
    private final List<String> runs = new ArrayList<>();

    @SingleCopy
    public void once() {
      runs.add("once");
    }

    public void everywhere() {
      runs.add("everywhere");
    }

    public List<String> runs() {
      return runs;
    }
  }

  private static final class Recorder implements ExclusiveWork {
    private final ExclusiveWork within = ExclusiveWork.withinProcess();
    private final List<String> asked = new ArrayList<>();

    @Override
    public Optional<Claim> tryClaim(String name) {
      asked.add(name);
      return within.tryClaim(name);
    }
  }

  @Test
  void aMarkedMethodRunsUnlessAnotherCopyRunsIt() {
    Recorder work = new Recorder();
    try (var context = new AnnotationConfigApplicationContext()) {
      context.registerBean(DefaultAdvisorAutoProxyCreator.class);
      context.registerBean(
          "singleCopyAdvisor",
          org.springframework.aop.Advisor.class,
          () ->
              WorkClaimsConfiguration.singleCopyAdvisor(
                  context.getBeanProvider(ExclusiveWork.class)));
      context.registerBean(ExclusiveWork.class, () -> work);
      context.registerBean(Job.class);
      context.refresh();
      Job job = context.getBean(Job.class);

      job.once();
      try (ExclusiveWork.Claim other = work.tryClaim("job:Job.once").orElseThrow()) {
        assertTrue(other.held());
        job.once();
        job.everywhere();
      }
      job.once();

      assertEquals(List.of("once", "everywhere", "once"), job.runs());
      assertEquals(
          List.of("job:Job.once", "job:Job.once", "job:Job.once", "job:Job.once"), work.asked);
    }
  }
}
