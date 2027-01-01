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
package com.yorel.muxon.services.instances;

import com.yorel.muxon.services.instances.PlatformInstances.Copy;
import com.yorel.muxon.services.instances.PlatformInstances.Database;
import com.yorel.muxon.services.instances.PlatformInstances.Redundancy;
import com.yorel.muxon.services.instances.PlatformInstances.Replica;
import com.yorel.muxon.services.instances.PlatformInstances.Service;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;

/** Reads which copies of Muxon run, and compares them with those that should. */
@org.springframework.stereotype.Service
public class PlatformInstancesService {

  private final JdbcTemplate db;
  private final ExpectedCopies expected;
  private final Duration missingAfter;

  public PlatformInstancesService(
      JdbcTemplate db,
      ExpectedCopies expected,
      @Value("${muxon.instances.missing-after:60s}") Duration missingAfter) {
    this.db = db;
    this.expected = expected;
    this.missingAfter = missingAfter;
  }

  private record Row(
      UUID id,
      String service,
      String name,
      String server,
      String version,
      Instant startedAt,
      Instant seenAt,
      double silentSeconds,
      boolean stopped) {

    Copy copy(boolean missing) {
      return new Copy(id, service, name, server, version, startedAt, seenAt, missing);
    }
  }

  public PlatformInstances current() {
    Map<String, List<Row>> rows = rows();
    List<Service> services = new ArrayList<>();
    List<Copy> copies = new ArrayList<>();
    rows.forEach(
        (service, all) -> {
          int wanted = expected.services().getOrDefault(service, 1);
          List<Row> running =
              all.stream()
                  .filter(r -> !r.stopped() && r.silentSeconds() < missingAfter.toSeconds())
                  .toList();
          services.add(new Service(service, wanted, running.size()));
          running.forEach(row -> copies.add(row.copy(false)));
          lost(all, missingAfter, wanted - running.size())
              .forEach(row -> copies.add(row.copy(true)));
        });
    Database database = database();
    return new PlatformInstances(redundancy(services, database), services, copies, database);
  }

  private Redundancy redundancy(List<Service> services, Database database) {
    if (!expected.severalCopies()) {
      return Redundancy.NOT_EXPECTED;
    }
    boolean complete =
        database.running() >= database.expected()
            && services.stream().allMatch(s -> s.running() >= s.expected());
    return complete ? Redundancy.COMPLETE : Redundancy.REDUCED;
  }

  /**
   * What has been missing for at least the given time, in words, or nothing. A copy that was
   * stopped on purpose and replaced in time is not missing, so an upgrade gives no result.
   */
  public List<String> missingFor(Duration time) {
    if (!expected.severalCopies() || !watchedFor(time)) {
      return List.of();
    }
    List<String> missing = new ArrayList<>();
    rows()
        .forEach(
            (service, all) -> {
              int wanted = expected.services().getOrDefault(service, 1);
              long seen = all.stream().filter(r -> r.silentSeconds() < time.toSeconds()).count();
              if (seen < wanted) {
                List<String> servers =
                    lost(all, time, wanted - seen).stream().map(Row::server).distinct().toList();
                missing.add(
                    "%s %d of %d%s"
                        .formatted(
                            service,
                            seen,
                            wanted,
                            servers.isEmpty()
                                ? ""
                                : " (missing on " + String.join(", ", servers) + ")"));
              }
            });
    Database database = database();
    if (database.running() < database.expected() && !databaseCompleteWithin(time)) {
      missing.add("database %d of %d".formatted(database.running(), database.expected()));
    }
    return missing;
  }

  /** Records that the database has all its copies, if it does. */
  public void recordDatabase() {
    if (expected.database() <= 1) {
      return;
    }
    Database database = database();
    db.update(
        database.running() >= database.expected()
            ? "INSERT INTO database_copies (complete_at) VALUES (now())"
                + " ON CONFLICT (id) DO UPDATE SET complete_at = now()"
            // The time starts to run even if the database was never complete.
            : "INSERT INTO database_copies (complete_at) VALUES (now()) ON CONFLICT DO NOTHING");
  }

  private boolean databaseCompleteWithin(Duration time) {
    return Boolean.TRUE.equals(
        db.queryForObject(
            "SELECT count(*) = 0 OR max(complete_at) > now() - make_interval(secs => ?)"
                + " FROM database_copies",
            Boolean.class,
            time.toSeconds()));
  }

  /** Right after Muxon starts, no copy can say what was there before. */
  private boolean watchedFor(Duration time) {
    return Boolean.TRUE.equals(
        db.queryForObject(
            "SELECT count(*) > 0 FROM service_instances WHERE stopped_at IS NULL"
                + " AND last_seen_at > now() - make_interval(secs => ?)"
                + " AND started_at < now() - make_interval(secs => ?)",
            Boolean.class,
            missingAfter.toSeconds(),
            time.toSeconds()));
  }

  /** The copies that ended without saying so, the latest first, but not those already replaced. */
  private static List<Row> lost(List<Row> all, Duration silentFor, long wanted) {
    return all.stream()
        .filter(row -> !row.stopped() && row.silentSeconds() >= silentFor.toSeconds())
        .limit(Math.max(wanted, 0))
        .toList();
  }

  /** Every service with its rows, the last seen first. */
  private Map<String, List<Row>> rows() {
    Map<String, List<Row>> rows = new TreeMap<>();
    expected.services().keySet().forEach(service -> rows.put(service, new ArrayList<>()));
    db.query(
        "SELECT *, extract(epoch FROM now() - last_seen_at) AS silent_seconds"
            + " FROM service_instances ORDER BY last_seen_at DESC, server, name",
        result -> {
          String service = result.getString("service");
          rows.computeIfAbsent(service, s -> new ArrayList<>())
              .add(
                  new Row(
                      result.getObject("id", UUID.class),
                      service,
                      result.getString("name"),
                      result.getString("server"),
                      result.getString("version"),
                      instant(result.getTimestamp("started_at")),
                      instant(result.getTimestamp("last_seen_at")),
                      result.getDouble("silent_seconds"),
                      result.getTimestamp("stopped_at") != null));
        });
    return rows;
  }

  private static Instant instant(Timestamp time) {
    return time.toInstant();
  }

  private Database database() {
    // Without the role pg_read_all_stats, PostgreSQL leaves every column of a replica but its name
    // out.
    List<Replica> replicas =
        db.query(
            "SELECT application_name, state, sync_state,"
                + " pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)::bigint AS lag"
                + " FROM pg_stat_replication ORDER BY application_name",
            (row, i) ->
                new Replica(
                    row.getString("application_name"),
                    row.getString("state"),
                    row.getString("sync_state"),
                    row.getObject("lag", Long.class)));
    boolean readable = replicas.stream().map(Replica::state).allMatch(Objects::nonNull);
    int following =
        (int)
            replicas.stream()
                .filter(replica -> !readable || "streaming".equals(replica.state()))
                .count();
    return new Database(expected.database(), 1 + following, readable, replicas);
  }
}
