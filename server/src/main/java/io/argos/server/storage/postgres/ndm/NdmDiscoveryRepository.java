/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.ndm.discovery.DiscoveryModel.Range;
import io.argos.server.ndm.discovery.DiscoveryModel.Result;
import io.argos.server.ndm.discovery.DiscoveryModel.Run;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Network discovery tables (V036; docs/24 section 7). */
@Repository
public class NdmDiscoveryRepository {

  private static final String RANGE =
      "id, name, cidrs::text[] AS cidrs, excludes::text[] AS excludes, public_ranges, pps, port,"
          + " interval_hours, credential_ids, auto_monitor, namespace, enabled, last_run_at,"
          + " next_run_at, created_at, updated_at";

  private static final String RUN =
      "id, range_id, trigger, status, addresses, probed, found, new_devices, missing, reason,"
          + " started_at, finished_at";

  /** The name is taken. */
  public static final class DuplicateName extends RuntimeException {
    private static final long serialVersionUID = 1L;

    DuplicateName() {
      super("duplicate range name");
    }
  }

  private final JdbcTemplate jdbc;

  public NdmDiscoveryRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(10);
  }

  /** Every range set. */
  public List<Range> ranges() {
    return jdbc.query(
        "SELECT " + RANGE + " FROM argos.ndm_discovery_ranges ORDER BY lower(name)",
        (rs, n) -> range(rs));
  }

  /** One range set. */
  public Optional<Range> range(UUID id) {
    List<Range> r =
        jdbc.query(
            "SELECT " + RANGE + " FROM argos.ndm_discovery_ranges WHERE id = ?",
            (rs, n) -> range(rs),
            id);
    return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
  }

  /** Inserts or replaces a range set. */
  public void save(Range r, @Nullable UUID userId, boolean insert) {
    try {
      if (insert) {
        jdbc.update(
            "INSERT INTO argos.ndm_discovery_ranges (id, name, cidrs, excludes, public_ranges, pps,"
                + " port, interval_hours, credential_ids, auto_monitor, namespace, enabled,"
                + " next_run_at, created_by, updated_by, created_at, updated_at) VALUES (?, ?,"
                + " ?::cidr[], ?::cidr[], ?, ?, ?, ?, ?::uuid[], ?, ?, ?, ?, ?, ?, ?, ?)",
            r.id(),
            r.name(),
            cidrs(r.cidrs()),
            cidrs(r.excludes()),
            r.publicRanges(),
            r.pps(),
            r.port(),
            r.intervalHours(),
            uuids(r.credentialIds()),
            r.autoMonitor(),
            r.namespace(),
            r.enabled(),
            ts(r.nextRunAt()),
            userId,
            userId,
            Timestamp.from(r.createdAt()),
            Timestamp.from(r.updatedAt()));
      } else {
        jdbc.update(
            "UPDATE argos.ndm_discovery_ranges SET name = ?, cidrs = ?::cidr[], excludes = ?::cidr[],"
                + " public_ranges = ?, pps = ?, port = ?, interval_hours = ?, credential_ids ="
                + " ?::uuid[], auto_monitor = ?, namespace = ?, enabled = ?, next_run_at = ?,"
                + " updated_by = ?, updated_at = ? WHERE id = ?",
            r.name(),
            cidrs(r.cidrs()),
            cidrs(r.excludes()),
            r.publicRanges(),
            r.pps(),
            r.port(),
            r.intervalHours(),
            uuids(r.credentialIds()),
            r.autoMonitor(),
            r.namespace(),
            r.enabled(),
            ts(r.nextRunAt()),
            userId,
            Timestamp.from(r.updatedAt()),
            r.id());
      }
    } catch (DuplicateKeyException e) {
      throw new DuplicateName();
    }
  }

  /** Deletes a range set (its runs cascade; discovered devices keep their rows). */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.ndm_discovery_ranges WHERE id = ?", id) > 0;
  }

  /** Stores when a range ran and runs next. */
  public void scheduled(UUID id, Instant lastRun, @Nullable Instant nextRun) {
    jdbc.update(
        "UPDATE argos.ndm_discovery_ranges SET last_run_at = ?, next_run_at = ? WHERE id = ?",
        Timestamp.from(lastRun),
        ts(nextRun),
        id);
  }

  /** Starts a run. */
  public void startRun(Run r, @Nullable UUID userId) {
    jdbc.update(
        "INSERT INTO argos.ndm_discovery_runs (id, range_id, trigger, status, addresses, started_by,"
            + " started_at) VALUES (?, ?, ?, 'running', ?, ?, ?)",
        r.id(),
        r.rangeId(),
        r.trigger(),
        r.addresses(),
        userId,
        Timestamp.from(r.startedAt()));
  }

  /** Ends a run. */
  public void finishRun(Run r) {
    jdbc.update(
        "UPDATE argos.ndm_discovery_runs SET status = ?, probed = ?, found = ?, new_devices = ?,"
            + " missing = ?, reason = ?, finished_at = ? WHERE id = ?",
        r.status(),
        r.probed(),
        r.found(),
        r.newDevices(),
        r.missing(),
        r.reason(),
        ts(r.finishedAt()),
        r.id());
  }

  /** Marks runs left running by a stopped server as failed. */
  public void failStale(Instant now) {
    jdbc.update(
        "UPDATE argos.ndm_discovery_runs SET status = 'failed', reason = 'server_stopped',"
            + " finished_at = ? WHERE status = 'running'",
        Timestamp.from(now));
  }

  /** The newest runs of a range set. */
  public List<Run> runs(UUID rangeId, int limit) {
    return jdbc.query(
        "SELECT "
            + RUN
            + " FROM argos.ndm_discovery_runs WHERE range_id = ? ORDER BY started_at DESC LIMIT ?",
        (rs, n) -> run(rs),
        rangeId,
        limit);
  }

  /** One run. */
  public Optional<Run> run(UUID id) {
    List<Run> r =
        jdbc.query(
            "SELECT " + RUN + " FROM argos.ndm_discovery_runs WHERE id = ?",
            (rs, n) -> run(rs),
            id);
    return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
  }

  /** Stores one result. */
  public void result(UUID runId, Result r) {
    jdbc.update(
        "INSERT INTO argos.ndm_discovery_results (run_id, address, outcome, sys_object_id,"
            + " sys_name, sys_descr, engine_id, credential_id, device_id, seen_at) VALUES (?,"
            + " ?::inet, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (run_id, address) DO NOTHING",
        runId,
        r.address().getHostAddress(),
        r.outcome(),
        cut(r.sysObjectId(), 512),
        cut(r.sysName(), 255),
        cut(r.sysDescr(), 1024),
        r.engineId(),
        r.credentialId(),
        r.deviceId(),
        Timestamp.from(r.seenAt()));
  }

  /** The results of a run in address order. */
  public List<Result> results(UUID runId, int limit) {
    return jdbc.query(
        "SELECT host(address) AS a, outcome, sys_object_id, sys_name, sys_descr, engine_id,"
            + " credential_id, device_id, seen_at FROM argos.ndm_discovery_results WHERE run_id = ?"
            + " ORDER BY address LIMIT ?",
        (rs, n) ->
            new Result(
                address(rs.getString("a")),
                rs.getString("outcome"),
                rs.getString("sys_object_id"),
                rs.getString("sys_name"),
                rs.getString("sys_descr"),
                rs.getString("engine_id"),
                rs.getObject("credential_id", UUID.class),
                rs.getObject("device_id", UUID.class),
                rs.getTimestamp("seen_at").toInstant()),
        runId,
        limit);
  }

  /** Deletes results older than {@code before} (90 days). */
  public int deleteResults(Instant before) {
    return jdbc.update(
        "DELETE FROM argos.ndm_discovery_results WHERE seen_at < ?", Timestamp.from(before));
  }

  /** Records the range set that found a device. */
  public void setRange(UUID deviceId, UUID rangeId) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET discovery_range_id = ? WHERE id = ?", rangeId, deviceId);
  }

  /**
   * Increments or resets the missing count of discovered devices of a range. A device the lifecycle
   * made inactive that answers again is polled again: polling back on, and its stale state counts
   * from now, so the next lifecycle pass does not make it inactive again before the runner has
   * polled it. A device an operator disabled stays disabled.
   */
  public void missing(UUID deviceId, boolean found, Instant now) {
    if (found) {
      jdbc.update(
          "UPDATE argos.ndm_devices SET missing_count = 0, enabled = enabled OR inactive_since IS"
              + " NOT NULL, state_since = CASE WHEN inactive_since IS NULL THEN state_since ELSE ?"
              + " END, inactive_since = NULL WHERE id = ?",
          Timestamp.from(now),
          deviceId);
    } else {
      jdbc.update(
          "UPDATE argos.ndm_devices SET missing_count = missing_count + 1 WHERE id = ?", deviceId);
    }
  }

  /**
   * Discovery lifecycle (docs/24 section 7): devices found by discovery, not pinned, unresponsive
   * for 7 days become inactive (polling off); inactive for 90 days they are deleted.
   *
   * @return devices deleted
   */
  public int lifecycle(Instant now) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET enabled = FALSE, inactive_since = ? WHERE source ="
            + " 'discovery' AND NOT pinned AND enabled AND inactive_since IS NULL AND state IN"
            + " ('down', 'unresponsive') AND state_since < ?",
        Timestamp.from(now),
        Timestamp.from(now.minus(java.time.Duration.ofDays(7))));
    return jdbc.update(
        "DELETE FROM argos.ndm_devices WHERE source = 'discovery' AND NOT pinned AND inactive_since"
            + " < ?",
        Timestamp.from(now.minus(java.time.Duration.ofDays(90))));
  }

  private static String cidrs(List<AddressRange> r) {
    StringBuilder sb = new StringBuilder("{");
    for (int i = 0; i < r.size(); i++) {
      sb.append(i == 0 ? "" : ",").append(r.get(i));
    }
    return sb.append('}').toString();
  }

  private static String uuids(List<UUID> u) {
    StringBuilder sb = new StringBuilder("{");
    for (int i = 0; i < u.size(); i++) {
      sb.append(i == 0 ? "" : ",").append(u.get(i));
    }
    return sb.append('}').toString();
  }

  private static @Nullable Timestamp ts(@Nullable Instant i) {
    return i == null ? null : Timestamp.from(i);
  }

  private static @Nullable String cut(@Nullable String s, int max) {
    return s == null || s.length() <= max ? s : s.substring(0, max);
  }

  private static List<AddressRange> ranges(@Nullable Array a) throws SQLException {
    List<AddressRange> out = new ArrayList<>();
    if (a != null) {
      for (Object o : (Object[]) a.getArray()) {
        out.add(AddressRange.parse(String.valueOf(o)));
      }
    }
    return out;
  }

  private static Range range(ResultSet rs) throws SQLException {
    List<UUID> creds = new ArrayList<>();
    Array a = rs.getArray("credential_ids");
    if (a != null) {
      for (Object o : (Object[]) a.getArray()) {
        creds.add(o instanceof UUID u ? u : UUID.fromString(String.valueOf(o)));
      }
    }
    int hours = rs.getInt("interval_hours");
    Integer interval = rs.wasNull() ? null : hours;
    Timestamp last = rs.getTimestamp("last_run_at");
    Timestamp next = rs.getTimestamp("next_run_at");
    return new Range(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        ranges(rs.getArray("cidrs")),
        ranges(rs.getArray("excludes")),
        rs.getBoolean("public_ranges"),
        rs.getInt("pps"),
        rs.getInt("port"),
        interval,
        creds,
        rs.getBoolean("auto_monitor"),
        rs.getString("namespace"),
        rs.getBoolean("enabled"),
        last == null ? null : last.toInstant(),
        next == null ? null : next.toInstant(),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant());
  }

  private static Run run(ResultSet rs) throws SQLException {
    Timestamp fin = rs.getTimestamp("finished_at");
    return new Run(
        rs.getObject("id", UUID.class),
        rs.getObject("range_id", UUID.class),
        rs.getString("trigger"),
        rs.getString("status"),
        rs.getInt("addresses"),
        rs.getInt("probed"),
        rs.getInt("found"),
        rs.getInt("new_devices"),
        rs.getInt("missing"),
        rs.getString("reason"),
        rs.getTimestamp("started_at").toInstant(),
        fin == null ? null : fin.toInstant());
  }

  private static InetAddress address(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }
}
