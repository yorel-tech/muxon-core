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
package com.yorel.muxon.db.repository;

import com.yorel.muxon.db.model.AlertEntity;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AlertRepository extends JpaRepository<AlertEntity, UUID> {

  List<AlertEntity> findByResolvedAtIsNull();

  @Query(
      "SELECT a FROM AlertEntity a WHERE"
          + " (:open IS NULL OR (:open = TRUE AND a.resolvedAt IS NULL)"
          + " OR (:open = FALSE AND a.resolvedAt IS NOT NULL))"
          + " AND (:severity IS NULL OR a.severity = :severity)")
  Page<AlertEntity> search(
      @Param("open") Boolean open, @Param("severity") String severity, Pageable pageable);
}
