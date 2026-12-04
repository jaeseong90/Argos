/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.report;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code reports}, {@code report_schedules} and {@code report_deliveries} (PostgreSQL V018; F-S12,
 * ADR-0010 C-275), and the read-only aggregates of {@code alert_events} and {@code events} that a
 * report shows. Who may read or change a row is decided by the services, not here.
 */
@Repository
public class ReportRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** How far back the open-alert count looks for the last transition of a unit. */
  public static final Duration OPEN_ALERT_LOOKBACK = Duration.ofDays(30);

  /** Top rules of an alert summary. */
  public static final int TOP_RULES = 5;

  private static final String REPORT_COLUMNS =
      "r.id, r.schedule_id, s.name, r.app_id, a.name, r.env, r.kind, r.period_from, r.period_to,"
          + " r.timezone, r.created_at, r.created_by, COALESCE(u.display_name, u.username),"
          + " r.body_version";

  private static final String REPORT_FROM =
      " FROM argos.reports r LEFT JOIN argos.report_schedules s ON s.id = r.schedule_id"
          + " LEFT JOIN argos.apps a ON a.id = r.app_id"
          + " LEFT JOIN argos.users u ON u.id = r.created_by";

  private static final String SCHEDULE_COLUMNS =
      "s.id, s.name, s.app_id, a.name, a.deleted_at IS NOT NULL, s.env, s.kind, s.send_time,"
          + " s.weekday, s.channel_ids, s.enabled, s.last_period_from, s.last_run_at,"
          + " s.last_status, s.last_report_id, s.created_by, s.created_at, s.updated_by,"
          + " COALESCE(u.display_name, u.username), s.updated_at";

  private static final String SCHEDULE_FROM =
      " FROM argos.report_schedules s LEFT JOIN argos.apps a ON a.id = s.app_id"
          + " LEFT JOIN argos.users u ON u.id = s.updated_by";

  /** The first FIRING of a unit (not a re-notification of an ongoing firing). */
  private static final String FIRING =
      "e.to_state = 'FIRING' AND COALESCE(e.from_state, 'OK') NOT IN ('FIRING', 'ACKED')";

  private final JdbcTemplate jdbc;

  public ReportRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  // --- reports ---------------------------------------------------------------------------------

  /**
   * A stored report.
   *
   * @param id the report id
   * @param scheduleId the schedule that made it, or null (on demand, or the schedule was deleted)
   * @param scheduleName that schedule's name, or null
   * @param appId the application, or null for all applications
   * @param appName the application's name, or null
   * @param env the environment (the application's, or the all-applications filter), or null
   * @param kind {@code daily} or {@code weekly}
   * @param periodFrom period start (UTC)
   * @param periodTo period end (exclusive)
   * @param timezone the time zone the period was cut in
   * @param createdAt creation time
   * @param createdBy the user of an on-demand report, or null
   * @param createdByName that user's display name, else user name, or null
   * @param bodyVersion the snapshot's schema version
   * @param bodyJson the snapshot as JSON text, or null in a list (not read there)
   */
  public record ReportRow(
      UUID id,
      @Nullable UUID scheduleId,
      @Nullable String scheduleName,
      @Nullable Integer appId,
      @Nullable String appName,
      @Nullable String env,
      String kind,
      Instant periodFrom,
      Instant periodTo,
      String timezone,
      Instant createdAt,
      @Nullable UUID createdBy,
      @Nullable String createdByName,
      int bodyVersion,
      @Nullable String bodyJson) {}

  /**
   * A report to insert.
   *
   * @param id the report id (UUIDv4)
   * @param scheduleId the schedule, or null
   * @param appId the application, or null for all applications
   * @param env the environment, or null
   * @param kind {@code daily} or {@code weekly}
   * @param periodFrom period start
   * @param periodTo period end (exclusive)
   * @param timezone the time zone of the period
   * @param createdAt creation time
   * @param createdBy the user, or null for a scheduled report
   * @param bodyJson the snapshot (compact JSON)
   * @param bodyVersion its schema version
   */
  public record NewReport(
      UUID id,
      @Nullable UUID scheduleId,
      @Nullable Integer appId,
      @Nullable String env,
      String kind,
      Instant periodFrom,
      Instant periodTo,
      String timezone,
      Instant createdAt,
      @Nullable UUID createdBy,
      String bodyJson,
      int bodyVersion) {}

  /**
   * The filters of the report list (all optional).
   *
   * @param appId reports of this application
   * @param allApps true: only reports of all applications
   * @param kind {@code daily} or {@code weekly}
   * @param periodFrom reports whose period starts at or after this
   * @param periodTo reports whose period starts before this
   * @param scheduleId reports of this schedule
   * @param onlyApps only reports of these applications, never one of all applications (ADR-0010
   *     C-276: a {@code listed} user's visible applications); null: every report
   */
  public record ReportFilter(
      @Nullable Integer appId,
      boolean allApps,
      @Nullable String kind,
      @Nullable Instant periodFrom,
      @Nullable Instant periodTo,
      @Nullable UUID scheduleId,
      java.util.@Nullable Collection<Integer> onlyApps) {

    /** A filter over every report. */
    public ReportFilter(
        @Nullable Integer appId,
        boolean allApps,
        @Nullable String kind,
        @Nullable Instant periodFrom,
        @Nullable Instant periodTo,
        @Nullable UUID scheduleId) {
      this(appId, allApps, kind, periodFrom, periodTo, scheduleId, null);
    }
  }

  /** The keyset of a list row: newest first by creation time, then id. */
  public record ReportKey(Instant createdAt, UUID id) {}

  /** Inserts a report. */
  public void insert(NewReport r) {
    jdbc.update(
        "INSERT INTO argos.reports (id, schedule_id, app_id, env, kind, period_from, period_to,"
            + " timezone, created_at, created_by, body, body_version)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
        r.id(),
        r.scheduleId(),
        r.appId(),
        r.env(),
        r.kind(),
        ts(r.periodFrom()),
        ts(r.periodTo()),
        r.timezone(),
        ts(r.createdAt()),
        r.createdBy(),
        r.bodyJson(),
        r.bodyVersion());
  }

  /** One report with its snapshot. */
  public Optional<ReportRow> find(UUID id) {
    return jdbc
        .query(
            "SELECT " + REPORT_COLUMNS + ", r.body::text" + REPORT_FROM + " WHERE r.id = ?",
            (rs, i) -> report(rs, true),
            id)
        .stream()
        .findFirst();
  }

  /** Reports matching {@code f}, newest first, after {@code after}, at most {@code limit}. */
  public List<ReportRow> list(ReportFilter f, @Nullable ReportKey after, int limit) {
    StringBuilder sql =
        new StringBuilder("SELECT ")
            .append(REPORT_COLUMNS)
            .append(REPORT_FROM)
            .append(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    if (f.appId() != null) {
      sql.append(" AND r.app_id = ?");
      args.add(f.appId());
    } else if (f.allApps()) {
      sql.append(" AND r.app_id IS NULL");
    }
    if (f.onlyApps() != null) {
      if (f.onlyApps().isEmpty()) {
        return List.of();
      }
      StringBuilder ids = new StringBuilder("{");
      for (Integer id : f.onlyApps()) {
        ids.append(ids.length() > 1 ? "," : "").append(id.intValue());
      }
      sql.append(" AND r.app_id = ANY (CAST(? AS integer[]))");
      args.add(ids.append('}').toString());
    }
    if (f.kind() != null) {
      sql.append(" AND r.kind = ?");
      args.add(f.kind());
    }
    if (f.periodFrom() != null) {
      sql.append(" AND r.period_from >= ?");
      args.add(ts(f.periodFrom()));
    }
    if (f.periodTo() != null) {
      sql.append(" AND r.period_from < ?");
      args.add(ts(f.periodTo()));
    }
    if (f.scheduleId() != null) {
      sql.append(" AND r.schedule_id = ?");
      args.add(f.scheduleId());
    }
    if (after != null) {
      sql.append(" AND (r.created_at < ? OR (r.created_at = ? AND r.id < ?))");
      args.add(ts(after.createdAt()));
      args.add(ts(after.createdAt()));
      args.add(after.id());
    }
    sql.append(" ORDER BY r.created_at DESC, r.id DESC LIMIT ?");
    args.add(limit);
    return jdbc.query(sql.toString(), (rs, i) -> report(rs, false), args.toArray());
  }

  /** Deletes the reports created before {@code cutoff} (their deliveries go with them). */
  public long deleteCreatedBefore(Instant cutoff) {
    return jdbc.update("DELETE FROM argos.reports WHERE created_at < ?", ts(cutoff));
  }

  // --- schedules -------------------------------------------------------------------------------

  /**
   * A report schedule.
   *
   * @param id the schedule id
   * @param name its name (user content)
   * @param appId the application, or null for all applications
   * @param appName the application's name, or null
   * @param appDeleted whether the application was deleted (the schedule no longer sends)
   * @param env the all-applications environment filter, or null
   * @param kind {@code daily} or {@code weekly}
   * @param sendTime {@code HH:mm} in the display time zone
   * @param weekday ISO day of week of a weekly send (1 = Monday)
   * @param channelIds the channels
   * @param enabled whether it sends
   * @param lastPeriodFrom start of the last claimed period, or null
   * @param lastRunAt the last run, or null
   * @param lastStatus {@code ok} or {@code build_failed}, or null
   * @param lastReportId the last report, or null
   * @param createdBy creator, or null
   * @param createdAt creation time
   * @param updatedBy last editor, or null
   * @param updatedByName that user's display name, else user name, or null
   * @param updatedAt time of the last change
   */
  public record ScheduleRow(
      UUID id,
      String name,
      @Nullable Integer appId,
      @Nullable String appName,
      boolean appDeleted,
      @Nullable String env,
      String kind,
      String sendTime,
      int weekday,
      List<UUID> channelIds,
      boolean enabled,
      @Nullable Instant lastPeriodFrom,
      @Nullable Instant lastRunAt,
      @Nullable String lastStatus,
      @Nullable UUID lastReportId,
      @Nullable UUID createdBy,
      Instant createdAt,
      @Nullable UUID updatedBy,
      @Nullable String updatedByName,
      Instant updatedAt) {

    public ScheduleRow {
      channelIds = List.copyOf(channelIds);
    }
  }

  /**
   * The values of a new schedule or of an update.
   *
   * @param name the name
   * @param appId the application, or null for all applications
   * @param env the all-applications environment filter, or null
   * @param kind {@code daily} or {@code weekly}
   * @param sendTime {@code HH:mm}
   * @param weekday ISO day of week (1 = Monday)
   * @param channelIds 1 to 10 channels
   * @param enabled whether it sends
   * @param lastPeriodFrom the period already considered sent (the latest due period at save)
   */
  public record ScheduleValues(
      String name,
      @Nullable Integer appId,
      @Nullable String env,
      String kind,
      String sendTime,
      int weekday,
      List<UUID> channelIds,
      boolean enabled,
      @Nullable Instant lastPeriodFrom) {

    public ScheduleValues {
      channelIds = List.copyOf(channelIds);
    }
  }

  /** The number of schedules. */
  public int countSchedules() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.report_schedules", Integer.class);
    return n == null ? 0 : n;
  }

  /** Inserts a schedule. */
  public void insertSchedule(UUID id, ScheduleValues v, @Nullable UUID user, Instant now) {
    jdbc.update(
        "INSERT INTO argos.report_schedules (id, name, app_id, env, kind, send_time, weekday,"
            + " channel_ids, enabled, last_period_from, created_by, created_at, updated_by,"
            + " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS uuid[]), ?, ?, ?, ?, ?, ?)",
        id,
        v.name(),
        v.appId(),
        v.env(),
        v.kind(),
        v.sendTime(),
        v.weekday(),
        uuidArray(v.channelIds()),
        v.enabled(),
        tsOrNull(v.lastPeriodFrom()),
        user,
        ts(now),
        user,
        ts(now));
  }

  /**
   * Replaces a schedule's values.
   *
   * @return whether the schedule exists
   */
  public boolean updateSchedule(UUID id, ScheduleValues v, @Nullable UUID user, Instant now) {
    return jdbc.update(
            "UPDATE argos.report_schedules SET name = ?, app_id = ?, env = ?, kind = ?,"
                + " send_time = ?, weekday = ?, channel_ids = CAST(? AS uuid[]), enabled = ?,"
                + " last_period_from = ?,"
                + " updated_by = ?, updated_at = ? WHERE id = ?",
            v.name(),
            v.appId(),
            v.env(),
            v.kind(),
            v.sendTime(),
            v.weekday(),
            uuidArray(v.channelIds()),
            v.enabled(),
            tsOrNull(v.lastPeriodFrom()),
            user,
            ts(now),
            id)
        > 0;
  }

  /**
   * Deletes a schedule (its reports stay, without the schedule).
   *
   * @return whether it existed
   */
  public boolean deleteSchedule(UUID id) {
    return jdbc.update("DELETE FROM argos.report_schedules WHERE id = ?", id) > 0;
  }

  /** One schedule. */
  public Optional<ScheduleRow> findSchedule(UUID id) {
    return jdbc
        .query(
            "SELECT " + SCHEDULE_COLUMNS + SCHEDULE_FROM + " WHERE s.id = ?",
            ReportRepository::schedule,
            id)
        .stream()
        .findFirst();
  }

  /** Every schedule, by name. */
  public List<ScheduleRow> schedules(int limit) {
    return jdbc.query(
        "SELECT " + SCHEDULE_COLUMNS + SCHEDULE_FROM + " ORDER BY lower(s.name), s.id LIMIT ?",
        ReportRepository::schedule,
        limit);
  }

  /** The enabled schedules whose application (if any) is not deleted. */
  public List<ScheduleRow> enabledSchedules() {
    return jdbc.query(
        "SELECT "
            + SCHEDULE_COLUMNS
            + SCHEDULE_FROM
            + " WHERE s.enabled AND (s.app_id IS NULL OR a.deleted_at IS NULL) ORDER BY s.id",
        ReportRepository::schedule);
  }

  /**
   * Claims the period starting at {@code periodFrom} for a schedule: succeeds once per period (the
   * stored claim moves only forward), whatever the number of server nodes.
   *
   * @return whether this call claimed it
   */
  public boolean claim(UUID scheduleId, Instant periodFrom, Instant now) {
    return jdbc.update(
            "UPDATE argos.report_schedules SET last_period_from = ?, last_run_at = ?"
                + " WHERE id = ? AND enabled"
                + " AND (last_period_from IS NULL OR last_period_from < ?)",
            ts(periodFrom),
            ts(now),
            scheduleId,
            ts(periodFrom))
        > 0;
  }

  /** Records the outcome of a run that claimed {@code periodFrom}. */
  public void recordRun(UUID scheduleId, String status, @Nullable UUID reportId, Instant now) {
    jdbc.update(
        "UPDATE argos.report_schedules SET last_run_at = ?, last_status = ?,"
            + " last_report_id = COALESCE(?, last_report_id) WHERE id = ?",
        ts(now),
        status,
        reportId,
        scheduleId);
  }

  /**
   * Gives a claimed period back after a failed build (the next tick may claim it again), unless
   * another claim moved on since.
   */
  public void releaseClaim(UUID scheduleId, Instant periodFrom, @Nullable Instant previous) {
    jdbc.update(
        "UPDATE argos.report_schedules SET last_period_from = ?"
            + " WHERE id = ? AND last_period_from = ?",
        tsOrNull(previous),
        scheduleId,
        ts(periodFrom));
  }

  // --- deliveries ------------------------------------------------------------------------------

  /**
   * A delivery of a report to one channel.
   *
   * @param id the delivery id
   * @param reportId the report
   * @param scheduleId the schedule, or null
   * @param channelId the channel
   * @param channelName the channel's name, or null
   * @param channelType the channel's type, or null
   * @param status {@code pending}, {@code sent}, {@code failed} or {@code dropped}
   * @param attempt attempts so far
   * @param statusCode HTTP status or SMTP reply of the last attempt, or null
   * @param error the error code of the last attempt, or null
   * @param createdAt creation time
   * @param updatedAt time of the last attempt
   * @param periodFrom the report's period start
   * @param periodTo the report's period end
   */
  public record DeliveryRow(
      UUID id,
      UUID reportId,
      @Nullable UUID scheduleId,
      UUID channelId,
      @Nullable String channelName,
      @Nullable String channelType,
      String status,
      int attempt,
      @Nullable Integer statusCode,
      @Nullable String error,
      Instant createdAt,
      Instant updatedAt,
      Instant periodFrom,
      Instant periodTo) {}

  /** Inserts a pending delivery. */
  public void insertDelivery(
      UUID id, UUID reportId, @Nullable UUID scheduleId, UUID channelId, Instant now) {
    jdbc.update(
        "INSERT INTO argos.report_deliveries (id, report_id, schedule_id, channel_id, status,"
            + " attempt, created_at, updated_at) VALUES (?, ?, ?, ?, 'pending', 0, ?, ?)",
        id,
        reportId,
        scheduleId,
        channelId,
        ts(now),
        ts(now));
  }

  /** Records an attempt of a delivery. */
  public void recordAttempt(
      UUID id,
      int attempt,
      String status,
      @Nullable Integer statusCode,
      @Nullable String error,
      Instant now) {
    jdbc.update(
        "UPDATE argos.report_deliveries SET attempt = ?, status = ?, status_code = ?, error = ?,"
            + " updated_at = ? WHERE id = ?",
        attempt,
        status,
        statusCode,
        error,
        ts(now),
        id);
  }

  /**
   * Ends the deliveries left {@code pending} by a stop of the server (their retries were in
   * memory): {@code failed} with {@code interrupted}.
   */
  public int failInterrupted(Instant before, Instant now) {
    return jdbc.update(
        "UPDATE argos.report_deliveries SET status = 'failed', error = 'interrupted',"
            + " updated_at = ? WHERE status = 'pending' AND updated_at < ?",
        ts(now),
        ts(before));
  }

  /** The deliveries of a schedule, newest first. */
  public List<DeliveryRow> deliveries(UUID scheduleId, int limit) {
    return jdbc.query(
        "SELECT d.id, d.report_id, d.schedule_id, d.channel_id, c.name, c.type, d.status,"
            + " d.attempt, d.status_code, d.error, d.created_at, d.updated_at, r.period_from,"
            + " r.period_to FROM argos.report_deliveries d"
            + " JOIN argos.reports r ON r.id = d.report_id"
            + " LEFT JOIN argos.notification_channels c ON c.id = d.channel_id"
            + " WHERE d.schedule_id = ? ORDER BY d.created_at DESC, d.id DESC LIMIT ?",
        ReportRepository::delivery,
        scheduleId,
        limit);
  }

  /** The delivery statuses of each schedule's last report: schedule id to status to count. */
  public Map<UUID, Map<String, Long>> lastDeliveryCounts() {
    Map<UUID, Map<String, Long>> out = new HashMap<>();
    jdbc.query(
        "SELECT s.id, d.status, count(*) FROM argos.report_schedules s"
            + " JOIN argos.report_deliveries d ON d.report_id = s.last_report_id"
            + " GROUP BY s.id, d.status",
        rs -> {
          out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new HashMap<>())
              .put(rs.getString(2), rs.getLong(3));
        });
    return out;
  }

  /** The deliveries of a report, oldest first. */
  public List<DeliveryRow> deliveriesOfReport(UUID reportId) {
    return jdbc.query(
        "SELECT d.id, d.report_id, d.schedule_id, d.channel_id, c.name, c.type, d.status,"
            + " d.attempt, d.status_code, d.error, d.created_at, d.updated_at, r.period_from,"
            + " r.period_to FROM argos.report_deliveries d"
            + " JOIN argos.reports r ON r.id = d.report_id"
            + " LEFT JOIN argos.notification_channels c ON c.id = d.channel_id"
            + " WHERE d.report_id = ? ORDER BY d.created_at, d.id",
        ReportRepository::delivery,
        reportId);
  }

  // --- report inputs ---------------------------------------------------------------------------

  /**
   * The scope of the alert and deploy aggregates: one application, or every application (optionally
   * of one environment). Server self alerts (no application) are never counted.
   *
   * @param appId the application, or null for every application
   * @param env the environment filter of every application, or null
   */
  public record Scope(@Nullable Integer appId, @Nullable String env) {}

  /**
   * The alert aggregates of a period.
   *
   * @param critical first FIRING transitions with severity critical
   * @param warn first FIRING transitions with severity warn
   * @param avgTimeToAckS mean seconds from a firing to its acknowledgement, or null
   * @param avgTimeToResolveS mean seconds from a firing to its resolution, or null
   */
  public record AlertCounts(
      long critical,
      long warn,
      @Nullable Double avgTimeToAckS,
      @Nullable Double avgTimeToResolveS) {}

  /** A rule of the alert summary with its firings. */
  public record RuleCount(UUID ruleId, String name, long firings) {}

  /** The firings (by severity) and the mean acknowledgement and resolution times of a period. */
  public AlertCounts alertCounts(Scope scope, Instant from, Instant to) {
    List<Object> args = new ArrayList<>();
    args.add(ts(from));
    args.add(ts(to));
    String where = scopeSql(scope, "e", args);
    String sql =
        "WITH e AS (SELECT e.to_state, e.from_state, e.severity, e.ts,"
            + " max(CASE WHEN "
            + FIRING
            + " THEN e.ts END) OVER (PARTITION BY e.rule_id, e.target_kind,"
            + " COALESCE(e.target_id, -1), COALESCE(e.target_name, '') ORDER BY e.ts, e.id"
            + " ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS last_firing"
            + " FROM argos.alert_events e WHERE e.ts >= ? AND e.ts < ?"
            + where
            + ") SELECT"
            + " count(*) FILTER (WHERE "
            + FIRING
            + " AND e.severity = 'critical'),"
            + " count(*) FILTER (WHERE "
            + FIRING
            + " AND e.severity = 'warn'),"
            + " avg(extract(epoch FROM e.ts - e.last_firing))"
            + " FILTER (WHERE e.to_state = 'ACKED' AND e.last_firing IS NOT NULL),"
            + " avg(extract(epoch FROM e.ts - e.last_firing))"
            + " FILTER (WHERE e.to_state = 'RESOLVED' AND e.last_firing IS NOT NULL)"
            + " FROM e";
    List<AlertCounts> rows =
        jdbc.query(
            sql,
            (rs, i) ->
                new AlertCounts(
                    rs.getLong(1), rs.getLong(2), nullableDouble(rs, 3), nullableDouble(rs, 4)),
            args.toArray());
    return rows.isEmpty() ? new AlertCounts(0, 0, null, null) : rows.get(0);
  }

  /** The rules with the most firings in a period, at most {@value #TOP_RULES}. */
  public List<RuleCount> topRules(Scope scope, Instant from, Instant to) {
    List<Object> args = new ArrayList<>();
    args.add(ts(from));
    args.add(ts(to));
    String where = scopeSql(scope, "e", args);
    args.add(TOP_RULES);
    return jdbc.query(
        "SELECT e.rule_id, r.name, count(*) AS firings FROM argos.alert_events e"
            + " JOIN argos.alert_rules r ON r.id = e.rule_id"
            + " WHERE e.ts >= ? AND e.ts < ?"
            + where
            + " AND "
            + FIRING
            + " GROUP BY e.rule_id, r.name ORDER BY firings DESC, r.name, e.rule_id LIMIT ?",
        (rs, i) -> new RuleCount(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3)),
        args.toArray());
  }

  /**
   * The alert units whose last transition before {@code at} (within {@link #OPEN_ALERT_LOOKBACK})
   * left them FIRING or ACKED: the alerts still open at the end of a period.
   */
  public long openAlerts(Scope scope, Instant at) {
    List<Object> args = new ArrayList<>();
    args.add(ts(at.minus(OPEN_ALERT_LOOKBACK)));
    args.add(ts(at));
    String where = scopeSql(scope, "e", args);
    Long n =
        jdbc.queryForObject(
            "SELECT count(*) FROM (SELECT DISTINCT ON (e.rule_id, e.target_kind,"
                + " COALESCE(e.target_id, -1), COALESCE(e.target_name, '')) e.to_state"
                + " FROM argos.alert_events e WHERE e.ts >= ? AND e.ts < ?"
                + where
                + " ORDER BY e.rule_id, e.target_kind, COALESCE(e.target_id, -1),"
                + " COALESCE(e.target_name, ''), e.ts DESC, e.id DESC) last"
                + " WHERE last.to_state IN ('FIRING', 'ACKED')",
            Long.class,
            args.toArray());
    return n == null ? 0 : n;
  }

  /**
   * A deploy marker of a period.
   *
   * @param ts time
   * @param appId the application
   * @param appName its name
   * @param version the deployed version, or null
   * @param title the title, or null
   */
  public record DeployRow(
      Instant ts, int appId, String appName, @Nullable String version, @Nullable String title) {}

  /** The deploy markers of a period, newest first, at most {@code limit}. */
  public List<DeployRow> deploys(Scope scope, Instant from, Instant to, int limit) {
    List<Object> args = new ArrayList<>();
    args.add(ts(from));
    args.add(ts(to));
    StringBuilder sql =
        new StringBuilder(
            "SELECT e.ts, e.app_id, a.name, e.version, e.title FROM argos.events e"
                + " JOIN argos.apps a ON a.id = e.app_id"
                + " WHERE e.type = 'deploy' AND e.ts >= ? AND e.ts < ?");
    if (scope.appId() != null) {
      sql.append(" AND e.app_id = ?");
      args.add(scope.appId());
    } else {
      sql.append(" AND a.deleted_at IS NULL");
      if (scope.env() != null) {
        sql.append(" AND a.env = ?");
        args.add(scope.env());
      }
    }
    sql.append(" ORDER BY e.ts DESC, e.id LIMIT ?");
    args.add(limit);
    return jdbc.query(
        sql.toString(),
        (rs, i) ->
            new DeployRow(
                rs.getTimestamp(1).toInstant(),
                rs.getInt(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5)),
        args.toArray());
  }

  /** The first FIRING transitions per application of a period (all-applications report rows). */
  public Map<Integer, Long> firingsByApp(Scope scope, Instant from, Instant to) {
    List<Object> args = new ArrayList<>();
    args.add(ts(from));
    args.add(ts(to));
    String where = scopeSql(scope, "e", args);
    Map<Integer, Long> out = new HashMap<>();
    jdbc.query(
        "SELECT e.app_id, count(*) FROM argos.alert_events e WHERE e.ts >= ? AND e.ts < ?"
            + where
            + " AND "
            + FIRING
            + " GROUP BY e.app_id",
        rs -> {
          out.put(rs.getInt(1), rs.getLong(2));
        },
        args.toArray());
    return out;
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** The scope condition on {@code alias}{@code .app_id}/{@code env}, appending its values. */
  private static String scopeSql(Scope scope, String alias, List<Object> args) {
    if (scope.appId() != null) {
      args.add(scope.appId());
      return " AND " + alias + ".app_id = ?";
    }
    if (scope.env() != null) {
      args.add(scope.env());
      return " AND " + alias + ".app_id IS NOT NULL AND " + alias + ".env = ?";
    }
    return " AND " + alias + ".app_id IS NOT NULL";
  }

  private static ReportRow report(ResultSet rs, boolean withBody) throws SQLException {
    return new ReportRow(
        rs.getObject(1, UUID.class),
        rs.getObject(2, UUID.class),
        rs.getString(3),
        (Integer) rs.getObject(4),
        rs.getString(5),
        rs.getString(6),
        rs.getString(7),
        rs.getTimestamp(8).toInstant(),
        rs.getTimestamp(9).toInstant(),
        rs.getString(10),
        rs.getTimestamp(11).toInstant(),
        rs.getObject(12, UUID.class),
        rs.getString(13),
        rs.getInt(14),
        withBody ? rs.getString(15) : null);
  }

  private static ScheduleRow schedule(ResultSet rs, int row) throws SQLException {
    List<UUID> channels = new ArrayList<>();
    Array array = rs.getArray(10);
    if (array != null) {
      Object[] values = (Object[]) array.getArray();
      for (Object v : values) {
        if (v instanceof UUID u) {
          channels.add(u);
        } else if (v != null) {
          channels.add(UUID.fromString(v.toString()));
        }
      }
    }
    return new ScheduleRow(
        rs.getObject(1, UUID.class),
        rs.getString(2),
        (Integer) rs.getObject(3),
        rs.getString(4),
        rs.getBoolean(5),
        rs.getString(6),
        rs.getString(7),
        rs.getString(8),
        rs.getInt(9),
        channels,
        rs.getBoolean(11),
        instant(rs, 12),
        instant(rs, 13),
        rs.getString(14),
        rs.getObject(15, UUID.class),
        rs.getObject(16, UUID.class),
        rs.getTimestamp(17).toInstant(),
        rs.getObject(18, UUID.class),
        rs.getString(19),
        rs.getTimestamp(20).toInstant());
  }

  private static DeliveryRow delivery(ResultSet rs, int row) throws SQLException {
    return new DeliveryRow(
        rs.getObject(1, UUID.class),
        rs.getObject(2, UUID.class),
        rs.getObject(3, UUID.class),
        rs.getObject(4, UUID.class),
        rs.getString(5),
        rs.getString(6),
        rs.getString(7),
        rs.getInt(8),
        (Integer) rs.getObject(9),
        rs.getString(10),
        rs.getTimestamp(11).toInstant(),
        rs.getTimestamp(12).toInstant(),
        rs.getTimestamp(13).toInstant(),
        rs.getTimestamp(14).toInstant());
  }

  private static String uuidArray(List<UUID> ids) {
    StringBuilder sb = new StringBuilder("{");
    for (int i = 0; i < ids.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(ids.get(i));
    }
    return sb.append('}').toString();
  }

  private static @Nullable Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }

  private static @Nullable Double nullableDouble(ResultSet rs, int column) throws SQLException {
    double v = rs.getDouble(column);
    return rs.wasNull() ? null : v;
  }

  private static Timestamp ts(Instant at) {
    return Timestamp.from(at);
  }

  private static @Nullable Timestamp tsOrNull(@Nullable Instant at) {
    return at == null ? null : Timestamp.from(at);
  }
}
