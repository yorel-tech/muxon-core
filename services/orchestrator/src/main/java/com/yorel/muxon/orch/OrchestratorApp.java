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
package com.yorel.muxon.orch;

import com.yorel.muxon.db.instances.ServiceIdentity;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.yorel.muxon")
@EnableScheduling
@EnableJpaRepositories(basePackages = "com.yorel.muxon.db.repository")
@EntityScan(basePackages = "com.yorel.muxon.db.model")
public class OrchestratorApp {
  public static void main(String[] args) {
    SpringApplication.run(OrchestratorApp.class, args);
  }

  @Bean
  public ServiceIdentity serviceIdentity() {
    return new ServiceIdentity("orchestrator");
  }
}
