/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.sqlserver.SqlServerProbe.DeadlockSource;
import io.argos.server.integrations.collectors.sqlserver.SqlServerShared.SqlServerTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.DeadlockReport.Participant;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server item {@value #ID} (docs/21 section 1, "데드락"): the deadlock reports ({@code
 * xml_deadlock_report}) the server recorded since the previous run, every 10 minutes, handed to the
 * DBM core ({@code DbmSink.deadlocks}).
 *
 * <ul>
 *   <li>Source, best first ({@link SqlServerProbe#deadlockSource()}): the ring buffer of Argos's
 *       optional {@code argos_deadlocks} session (setup SQL), the ring buffer of the built-in
 *       {@code system_health} session, or the {@code system_health} event files. Nothing is created
 *       or changed on the server; with no source the item is unavailable ({@code
 *       sqlserver_xe_session_missing}).
 *   <li>The XML is taken apart by the server (XQuery in the statement): one row per process, the
 *       collector parses no XML. The report document itself is passed on raw (at most {@value
 *       #MAX_REPORT_CHARS} characters, else without it) for the core to mask.
 *   <li>Reports newer than the newest one read (the first run: the last {@link #FIRST_LOOKBACK}),
 *       at most {@value #MAX_REPORTS} per run, oldest first; the rest come next run. The report's
 *       id is its time and its process ids (stable across reads), so the core drops repeats after
 *       an Argos restart.
 *   <li>Event times are UTC already (extended events), unlike the server's {@code datetime}.
 * </ul>
 */
public final class SqlServerDeadlocksItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_deadlocks";

  /** Reports read per run at most. */
  static final int MAX_REPORTS = 100;

  /** The longest report document passed on, in characters. */
  static final int MAX_REPORT_CHARS = 1024 * 1024;

  /** How far back the first run reads. */
  static final Duration FIRST_LOOKBACK = Duration.ofHours(24);

  private static final DateTimeFormatter XE_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS");

  /** A new item on {@code shared}. */
  public SqlServerDeadlocksItem(SqlServerShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofMinutes(10);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(60);
  }

  @Override
  Capability capability(SqlServerProbe probe) {
    if (!probe.serverState()) {
      return noServerState(probe);
    }
    if (probe.deadlockSource() == DeadlockSource.NONE) {
      return Capability.unavailable(
          Reasons.SQLSERVER_XE_SESSION_MISSING, Reasons.hint(Reasons.SQLSERVER_XE_SESSION_MISSING));
    }
    return Capability.available();
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    SqlServerProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlServerTargetState st = shared.state(context.target());
    SqlSession sql = metered(context);
    Instant now = context.clock().instant();
    Instant after = st.deadlocksAfter;
    if (after == null) {
      after = now.minus(FIRST_LOOKBACK);
    }
    List<Row> rows = read(sql, probe.deadlockSource(), after);
    List<DeadlockReport> reports = reports(rows);
    Instant newest = after;
    for (DeadlockReport r : reports) {
      if (r.at().isAfter(newest)) {
        newest = r.at();
      }
    }
    st.deadlocksAfter = newest;
    if (!reports.isEmpty()) {
      context.dbm().deadlocks(context.target(), reports);
    }
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("source", probe.deadlockSource().name().toLowerCase(Locale.ROOT));
    facts.put("reports", Integer.toString(reports.size()));
    long withoutDocument = reports.stream().filter(r -> r.rawReport() == null).count();
    if (withoutDocument > 0) {
      facts.put("reports_without_document", Long.toString(withoutDocument));
    }
    if (reports.size() >= MAX_REPORTS) {
      facts.put("more_pending", "true");
    }
    return ItemResult.ok(facts);
  }

  private static List<Row> read(SqlSession sql, DeadlockSource source, Instant after)
      throws SQLException {
    String since = xeTime(after);
    return switch (source) {
      case ARGOS_RING_BUFFER, SYSTEM_HEALTH_RING_BUFFER ->
          sql.query(
              SqlServerSql.DEADLOCKS_RING_BUFFER,
              SqlSession.MAX_ROWS,
              SqlServerDeadlocksItem::row,
              source.session(),
              MAX_REPORTS,
              since);
      case SYSTEM_HEALTH_FILE ->
          sql.query(
              SqlServerSql.DEADLOCKS_EVENT_FILE,
              SqlSession.MAX_ROWS,
              SqlServerDeadlocksItem::row,
              MAX_REPORTS,
              since);
      case NONE -> List.of();
    };
  }

  /** An instant as the {@code datetime2} text the statements compare with (style 126, UTC). */
  static String xeTime(Instant t) {
    return LocalDateTime.ofInstant(t.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)
        .format(XE_TIME);
  }

  private static Row row(ResultSet r) throws SQLException {
    Instant at = SqlServerRows.utc(r, 1);
    Long spid = Cols.longOrNull(r, 6);
    return new Row(
        at,
        r.getString(2),
        r.getString(3),
        r.getString(4),
        r.getString(5),
        spid == null ? null : Long.toString(spid),
        r.getString(7),
        r.getString(8),
        r.getString(9),
        r.getString(10),
        r.getString(11),
        r.getString(12));
  }

  /**
   * The reports of the rows (one row per process, the rows of a report next to each other, in time
   * order). Rows without a time are dropped.
   */
  static List<DeadlockReport> reports(List<Row> rows) {
    Map<String, List<Row>> byReport = new LinkedHashMap<>();
    for (Row r : rows) {
      if (r.at == null) {
        continue;
      }
      String key = r.at + "|" + (r.document == null ? 0 : r.document.hashCode());
      byReport.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
    }
    List<DeadlockReport> out = new ArrayList<>(byReport.size());
    for (List<Row> group : byReport.values()) {
      Row first = group.get(0);
      TreeSet<String> processIds = new TreeSet<>();
      List<Participant> participants = new ArrayList<>(group.size());
      String victimSession = null;
      for (Row r : group) {
        if (r.processId == null) {
          continue;
        }
        processIds.add(r.processId);
        boolean victim = r.processId.equals(first.victim) || r.processId.equals(first.victim2);
        String session = r.spid == null ? r.processId : r.spid;
        if (victim && victimSession == null) {
          victimSession = session;
        }
        participants.add(
            new Participant(
                session,
                victim,
                r.database,
                r.login,
                r.application,
                r.waitResource,
                r.lockMode,
                SqlServerRows.cut(r.inputBuffer, SqlServerSql.TEXT_LIMIT)));
      }
      String document =
          first.document != null && first.document.length() <= MAX_REPORT_CHARS
              ? SqlServerRows.redact(first.document)
              : null;
      out.add(
          new DeadlockReport(
              first.at, reportId(first.at, processIds), victimSession, participants, document));
    }
    return out;
  }

  /**
   * The id of a report: its time and a hash of its process ids (memory addresses of the engine,
   * unique at that time), the same from the ring buffer and the event files.
   */
  static String reportId(Instant at, Iterable<String> processIds) {
    String joined = String.join(",", processIds);
    long micros = ChronoUnit.MICROS.between(Instant.EPOCH, at);
    return "xe:" + micros + ":" + SqlServerRows.hash64(joined.getBytes(StandardCharsets.UTF_8));
  }

  /** One process of one report as read. */
  record Row(
      @Nullable Instant at,
      @Nullable String victim,
      @Nullable String victim2,
      @Nullable String document,
      @Nullable String processId,
      @Nullable String spid,
      @Nullable String database,
      @Nullable String login,
      @Nullable String application,
      @Nullable String waitResource,
      @Nullable String lockMode,
      @Nullable String inputBuffer) {}
}
