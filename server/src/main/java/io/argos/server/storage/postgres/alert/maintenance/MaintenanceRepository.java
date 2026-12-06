/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.maintenance;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code maintenance_windows} (PostgreSQL V025, ADR-0010 C-285 (2)) and the {@code events} rows of
 * type {@code maintenance} (phase {@code start} and {@code end}) that draw the maintenance bands of
 * the charts.
 */
@Repository
public class MaintenanceRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Rows a list returns at most (the server limit is 200; rows past it are a safety margin). */
  public static final int MAX_LIST = 1_000;

  private static final String LOCK =
      "SELECT pg_advisory_xact_lock(hashtext('argos.maintenance_windows'))";

  private static final String COLUMNS =
      "id, name, reason, origin, all_apps, app_ids, app_groups, team_ids, envs, instance_ids,"
          + " rule_ids, schedule_kind, starts_at, ends_at, weekdays, start_time, duration_minutes,"
          + " until_date, ended_early_at, skip_until, start_event_for, end_event_for, created_by,"
          + " created_at, updated_by, updated_at, version";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public MaintenanceRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /**
   * One {@code maintenance_windows} row (see V025 for the columns).
   *
   * @param id the window
   * @param name operator text
   * @param reason operator text, or null
   * @param origin {@code maintenance} or {@code mute}
   * @param allApps every application
   * @param appIds applications
   * @param appGroups application groups
   * @param teamIds teams
   * @param envs environments
   * @param instanceIds instances
   * @param ruleIds rules
   * @param scheduleKind {@code once} or {@code weekly}
   * @param startsAt once: start
   * @param endsAt once: end
   * @param weekdays weekly: bit mask (bit 0 Monday)
   * @param startTime weekly: local start time
   * @param durationMinutes weekly: occurrence length
   * @param untilDate weekly: last start day, or null
   * @param endedEarlyAt the early end, or null
   * @param skipUntil weekly: not active before, or null
   * @param startEventFor occurrence whose start events were written, or null
   * @param endEventFor occurrence whose end events were written, or null
   * @param createdBy creator, or null
   * @param createdAt creation time (null before insert)
   * @param updatedBy last changer, or null
   * @param updatedAt last change (null before insert)
   * @param version version
   */
  public record WindowRow(
      UUID id,
      String name,
      String reason,
      String origin,
      boolean allApps,
      List<Integer> appIds,
      List<String> appGroups,
      List<UUID> teamIds,
      List<String> envs,
      List<Integer> instanceIds,
      List<UUID> ruleIds,
      String scheduleKind,
      Instant startsAt,
      Instant endsAt,
      Integer weekdays,
      LocalTime startTime,
      Integer durationMinutes,
      LocalDate untilDate,
      Instant endedEarlyAt,
      Instant skipUntil,
      Instant startEventFor,
      Instant endEventFor,
      UUID createdBy,
      Instant createdAt,
      UUID updatedBy,
      Instant updatedAt,
      int version) {

    /** Copies. */
    public WindowRow {
      appIds = List.copyOf(appIds);
      appGroups = List.copyOf(appGroups);
      teamIds = List.copyOf(teamIds);
      envs = List.copyOf(envs);
      instanceIds = List.copyOf(instanceIds);
      ruleIds = List.copyOf(ruleIds);
    }
  }

  /** Every window (at most {@link #MAX_LIST}), by start then id. */
  public List<WindowRow> all() {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + " FROM argos.maintenance_windows ORDER BY COALESCE(starts_at, created_at), id"
            + " LIMIT "
            + MAX_LIST,
        MaintenanceRepository::row);
  }

  /** The window {@code id}. */
  public Optional<WindowRow> find(UUID id) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + " FROM argos.maintenance_windows WHERE id = ?",
            MaintenanceRepository::row,
            id)
        .stream()
        .findFirst();
  }

  /** The windows of one origin, by start. */
  public List<WindowRow> byOrigin(String origin) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + " FROM argos.maintenance_windows WHERE origin = ? ORDER BY starts_at, id LIMIT "
            + MAX_LIST,
        MaintenanceRepository::row,
        origin);
  }

  /**
   * Inserts windows unless the table would hold more than {@code max} rows (one transaction under
   * an advisory lock).
   *
   * @return false when the limit would be exceeded (nothing inserted)
   */
  public boolean insertAll(List<WindowRow> rows, int max) {
    Boolean done =
        transactions.execute(
            status -> {
              jdbc.execute(LOCK);
              Integer n =
                  jdbc.queryForObject(
                      "SELECT count(*) FROM argos.maintenance_windows", Integer.class);
              if ((n == null ? 0 : n) + rows.size() > max) {
                return false;
              }
              for (WindowRow r : rows) {
                jdbc.update(
                    con -> {
                      PreparedStatement ps =
                          con.prepareStatement(
                              "INSERT INTO argos.maintenance_windows (id, name, reason, origin,"
                                  + " all_apps, app_ids, app_groups, team_ids, envs, instance_ids,"
                                  + " rule_ids, schedule_kind, starts_at, ends_at, weekdays,"
                                  + " start_time, duration_minutes, until_date, created_by,"
                                  + " created_at, updated_by, updated_at, version) VALUES (?, ?,"
                                  + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), ?,"
                                  + " now(), 1)");
                      ps.setObject(1, r.id());
                      int i = bindBody(ps, con, r, 2);
                      ps.setObject(i++, r.createdBy());
                      ps.setObject(i, r.createdBy());
                      return ps;
                    });
              }
              return true;
            });
    return Boolean.TRUE.equals(done);
  }

  /**
   * Replaces the editable fields of a window when its version is {@code expectedVersion} (raising
   * the version; an occurrence's event bookkeeping and the early end are reset when the schedule
   * changes).
   *
   * @return false when the window does not exist or its version moved
   */
  public boolean update(WindowRow r, int expectedVersion) {
    int n =
        jdbc.update(
            con -> {
              PreparedStatement ps =
                  con.prepareStatement(
                      "UPDATE argos.maintenance_windows SET name = ?, reason = ?, origin = ?,"
                          + " all_apps = ?, app_ids = ?, app_groups = ?, team_ids = ?, envs = ?,"
                          + " instance_ids = ?, rule_ids = ?, schedule_kind = ?, starts_at = ?,"
                          + " ends_at = ?, weekdays = ?, start_time = ?, duration_minutes = ?,"
                          + " until_date = ?, ended_early_at = ?, skip_until = ?, updated_by = ?,"
                          + " updated_at = now(), version = version + 1 WHERE id = ? AND"
                          + " version = ?");
              int i = bindBody(ps, con, r, 1);
              ts(ps, i++, r.endedEarlyAt());
              ts(ps, i++, r.skipUntil());
              ps.setObject(i++, r.updatedBy());
              ps.setObject(i++, r.id());
              ps.setInt(i, expectedVersion);
              return ps;
            });
    return n > 0;
  }

  /** Deletes a window; false when it does not exist. */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.maintenance_windows WHERE id = ?", id) > 0;
  }

  /** Records the occurrence whose start events were written. */
  public void markStartEvents(UUID id, Instant occurrenceStart) {
    jdbc.update(
        "UPDATE argos.maintenance_windows SET start_event_for = ? WHERE id = ?",
        Timestamp.from(occurrenceStart),
        id);
  }

  /** Records the occurrence whose end events were written. */
  public void markEndEvents(UUID id, Instant occurrenceStart) {
    jdbc.update(
        "UPDATE argos.maintenance_windows SET end_event_for = ? WHERE id = ?",
        Timestamp.from(occurrenceStart),
        id);
  }

  /**
   * Deletes the windows that finished before {@code cutoff}: one-off windows that ended, weekly
   * windows whose last day is before the cutoff's day.
   *
   * @return the number deleted
   */
  public int deleteFinishedBefore(Instant cutoff, LocalDate cutoffDay) {
    return jdbc.update(
        "DELETE FROM argos.maintenance_windows WHERE (schedule_kind = 'once' AND ends_at < ?)"
            + " OR (schedule_kind = 'weekly' AND until_date IS NOT NULL AND until_date < ?)",
        Timestamp.from(cutoff),
        java.sql.Date.valueOf(cutoffDay));
  }

  /**
   * One {@code events} row of type {@code maintenance}.
   *
   * @param appId the application
   * @param ts the start or end of the occurrence
   * @param title the window's name (operator text)
   * @param detailJson {@code {"phase":"start|end","window_id":"..."}}
   */
  public record EventInsert(int appId, Instant ts, String title, String detailJson) {}

  /** Inserts {@code maintenance} events (no env and no instance: the whole application). */
  public void insertEvents(List<EventInsert> events) {
    if (events.isEmpty()) {
      return;
    }
    List<Object[]> args = new ArrayList<>(events.size());
    for (EventInsert e : events) {
      args.add(
          new Object[] {
            UUID.randomUUID(),
            e.appId(),
            e.title() == null || e.title().length() <= 256
                ? e.title()
                : e.title().substring(0, 256),
            e.detailJson(),
            Timestamp.from(e.ts())
          });
    }
    jdbc.batchUpdate(
        "INSERT INTO argos.events (id, app_id, env, instance_id, type, title, detail, ts,"
            + " created_by) VALUES (?, ?, NULL, NULL, 'maintenance', ?, ?::jsonb, ?, NULL)",
        args);
  }

  /** Every application id (an {@code all_apps} window's events), at most {@code limit}. */
  public List<Integer> allAppIds(int limit) {
    return jdbc.queryForList(
        "SELECT id FROM argos.apps WHERE deleted_at IS NULL ORDER BY id LIMIT ?",
        Integer.class,
        limit);
  }

  /** The applications of a group (case-sensitive name). */
  public List<Integer> appsOfGroup(String group) {
    return jdbc.queryForList(
        "SELECT id FROM argos.apps WHERE app_group = ? AND deleted_at IS NULL ORDER BY id",
        Integer.class,
        group);
  }

  /** Which of {@code teamIds} exist. */
  public List<UUID> existingTeams(List<UUID> teamIds) {
    if (teamIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          PreparedStatement ps =
              con.prepareStatement("SELECT id FROM argos.teams WHERE id = ANY(?)");
          ps.setArray(1, con.createArrayOf("uuid", teamIds.toArray()));
          return ps;
        },
        (rs, i) -> rs.getObject(1, UUID.class));
  }

  private static int bindBody(PreparedStatement ps, Connection con, WindowRow r, int start)
      throws SQLException {
    int i = start;
    ps.setString(i++, r.name());
    ps.setString(i++, r.reason());
    ps.setString(i++, r.origin());
    ps.setBoolean(i++, r.allApps());
    ps.setArray(i++, con.createArrayOf("int4", r.appIds().toArray()));
    ps.setArray(i++, con.createArrayOf("text", r.appGroups().toArray()));
    ps.setArray(i++, con.createArrayOf("uuid", r.teamIds().toArray()));
    ps.setArray(i++, con.createArrayOf("text", r.envs().toArray()));
    ps.setArray(i++, con.createArrayOf("int4", r.instanceIds().toArray()));
    ps.setArray(i++, con.createArrayOf("uuid", r.ruleIds().toArray()));
    ps.setString(i++, r.scheduleKind());
    ts(ps, i++, r.startsAt());
    ts(ps, i++, r.endsAt());
    if (r.weekdays() == null) {
      ps.setNull(i++, Types.SMALLINT);
    } else {
      ps.setShort(i++, r.weekdays().shortValue());
    }
    if (r.startTime() == null) {
      ps.setNull(i++, Types.TIME);
    } else {
      ps.setTime(i++, Time.valueOf(r.startTime()));
    }
    if (r.durationMinutes() == null) {
      ps.setNull(i++, Types.INTEGER);
    } else {
      ps.setInt(i++, r.durationMinutes());
    }
    if (r.untilDate() == null) {
      ps.setNull(i++, Types.DATE);
    } else {
      ps.setDate(i++, java.sql.Date.valueOf(r.untilDate()));
    }
    return i;
  }

  private static void ts(PreparedStatement ps, int i, Instant t) throws SQLException {
    if (t == null) {
      ps.setNull(i, Types.TIMESTAMP_WITH_TIMEZONE);
    } else {
      ps.setTimestamp(i, Timestamp.from(t));
    }
  }

  private static WindowRow row(ResultSet rs, int n) throws SQLException {
    int wd = rs.getInt(15);
    Integer weekdays = rs.wasNull() ? null : wd;
    Time st = rs.getTime(16);
    int dm = rs.getInt(17);
    Integer duration = rs.wasNull() ? null : dm;
    java.sql.Date until = rs.getDate(18);
    return new WindowRow(
        rs.getObject(1, UUID.class),
        rs.getString(2),
        rs.getString(3),
        rs.getString(4),
        rs.getBoolean(5),
        ints(rs.getArray(6)),
        strings(rs.getArray(7)),
        uuids(rs.getArray(8)),
        strings(rs.getArray(9)),
        ints(rs.getArray(10)),
        uuids(rs.getArray(11)),
        rs.getString(12),
        instant(rs.getTimestamp(13)),
        instant(rs.getTimestamp(14)),
        weekdays,
        st == null ? null : st.toLocalTime(),
        duration,
        until == null ? null : until.toLocalDate(),
        instant(rs.getTimestamp(19)),
        instant(rs.getTimestamp(20)),
        instant(rs.getTimestamp(21)),
        instant(rs.getTimestamp(22)),
        rs.getObject(23, UUID.class),
        instant(rs.getTimestamp(24)),
        rs.getObject(25, UUID.class),
        instant(rs.getTimestamp(26)),
        rs.getInt(27));
  }

  private static List<Integer> ints(Array a) throws SQLException {
    if (a == null) {
      return List.of();
    }
    Object[] v = (Object[]) a.getArray();
    List<Integer> out = new ArrayList<>(v.length);
    for (Object o : v) {
      out.add(((Number) o).intValue());
    }
    return out;
  }

  private static List<String> strings(Array a) throws SQLException {
    if (a == null) {
      return List.of();
    }
    return Arrays.stream((Object[]) a.getArray()).map(String::valueOf).toList();
  }

  private static List<UUID> uuids(Array a) throws SQLException {
    if (a == null) {
      return List.of();
    }
    List<UUID> out = new ArrayList<>();
    for (Object o : (Object[]) a.getArray()) {
      out.add(o instanceof UUID u ? u : UUID.fromString(String.valueOf(o)));
    }
    return out;
  }

  private static Instant instant(Timestamp t) {
    return t == null ? null : t.toInstant();
  }
}
