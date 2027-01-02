/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.plugins;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.common.EncryptionUtil;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.RowMapper;

/** The two tables of {@link PluginAuthority}, in memory. */
final class FakeAuthorityDatabase {

  final JdbcOperations db = mock(JdbcOperations.class);

  /** Added to the real time. */
  final AtomicLong clock = new AtomicLong();

  private final Map<String, Long> validFrom = new ConcurrentHashMap<>();
  private volatile String[] authority;

  @SuppressWarnings("unchecked")
  FakeAuthorityDatabase() {
    EncryptionUtil.setKey(EncryptionUtil.generateKey());
    when(db.queryForObject(contains("clock_timestamp"), eq(Long.class)))
        .thenAnswer(call -> System.currentTimeMillis() + clock.get());
    when(db.query(contains("FROM plugin_authority"), any(RowMapper.class)))
        .thenAnswer(
            call -> {
              if (authority == null) {
                return List.of();
              }
              ResultSet row = mock(ResultSet.class);
              when(row.getString(1)).thenReturn(authority[0]);
              when(row.getString(2)).thenReturn(authority[1]);
              return List.of(((RowMapper<Object>) call.getArgument(1)).mapRow(row, 0));
            });
    when(db.update(startsWith("INSERT INTO plugin_authority"), any(Object[].class)))
        .thenAnswer(
            call -> {
              if (authority != null) {
                return 0;
              }
              authority = new String[] {call.getArgument(1), call.getArgument(2)};
              return 1;
            });
    when(db.update(contains("valid_from_ms"), any(Object[].class)))
        .thenAnswer(
            call -> {
              validFrom.put(call.getArgument(1), call.getArgument(2));
              return 1;
            });
    when(db.queryForList(contains("valid_from_ms"), eq(Long.class), anyString()))
        .thenAnswer(
            call ->
                validFrom.containsKey((String) call.getArgument(2))
                    ? List.of(validFrom.get((String) call.getArgument(2)))
                    : List.of());
  }
}
