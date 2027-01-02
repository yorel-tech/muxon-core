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

import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Claims on work that only one copy of Muxon may do. */
@AutoConfiguration(after = HibernateJpaAutoConfiguration.class)
public class WorkClaimsConfiguration {

  @Bean
  @ConditionalOnMissingBean(ExclusiveWork.class)
  public WorkClaims workClaims(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      @Value("${muxon.worker.claim-timeout-seconds:120}") long claimTimeoutSeconds) {
    return new WorkClaims(
        new JdbcTemplate(dataSource),
        ownTransaction(transactionManager),
        Duration.ofSeconds(claimTimeoutSeconds));
  }

  @Bean
  public VmPlacements vmPlacements(
      DataSource dataSource, PlatformTransactionManager transactionManager) {
    return new VmPlacements(
        new NamedParameterJdbcTemplate(dataSource), ownTransaction(transactionManager));
  }

  @Bean
  public PlacementStore placementStore(
      DataSource dataSource, ObjectProvider<StorageOverrideRepository> overrides) {
    return new PlacementStore(new NamedParameterJdbcTemplate(dataSource), overrides::getObject);
  }

  @Bean
  public VmMoves vmMoves(DataSource dataSource) {
    return new VmMoves(new NamedParameterJdbcTemplate(dataSource));
  }

  private static TransactionTemplate ownTransaction(PlatformTransactionManager manager) {
    TransactionTemplate template = new TransactionTemplate(manager);
    template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return template;
  }

  /** The claim is taken before the transaction of the method starts, and released after it. */
  @Bean
  @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
  static Advisor singleCopyAdvisor(ObjectProvider<ExclusiveWork> work) {
    DefaultPointcutAdvisor advisor =
        new DefaultPointcutAdvisor(
            AnnotationMatchingPointcut.forMethodAnnotation(SingleCopy.class),
            new SingleCopyInterceptor(work::getObject));
    advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return advisor;
  }
}
