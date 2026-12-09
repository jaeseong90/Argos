/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * {@code mysql_query_metrics} (docs/21 sections 3.1 and 3.2): the cumulative statement statistics
 * of {@code performance_schema.events_statements_summary_by_digest}, every 10 seconds, to the DBM
 * core, which computes the increases.
 *
 * <ul>
 *   <li>A poll reads only the rows that ran since the previous poll ({@code LAST_SEEN}, relative to
 *       the database's own clock, with a margin); the first poll after a start reads every row. A
 *       row missing from a poll did not run in that window (CORE, C-306).
 *   <li>Texts are read only for the rows the core lacks ({@link DbmSink#needsText}), at most {@link
 *       #MAX_TEXTS} per poll in batches of {@link #TEXT_BATCH}: on 8.0.3+ the sample statement
 *       ({@code QUERY_SAMPLE_TEXT}, raw, masked by the core) when the server did not cut it, else
 *       the digest text.
 *   <li>The row of statements that found the digest table full ({@code DIGEST} NULL) has no text or
 *       signature: it is not passed; when it grows the poll is marked truncated and the item warns
 *       {@code mysql_digest_table_full}.
 *   <li>Sums of the digest table are unsigned 64-bit picoseconds: they are divided in SQL and read
 *       as doubles, never as signed longs.
 * </ul>
 */
final class MysqlQueryMetricsItem extends MysqlItem {

  /** The item id. */
  static final String ID = "mysql_query_metrics";

  /** Most texts read per poll (CORE, C-306). */
  static final int MAX_TEXTS = 1_000;

  /** Digests per text query (the placeholders of {@link #TEXTS}). */
  static final int TEXT_BATCH = 50;

  /** Longest text passed (CORE's cap; longer ones are cut and marked). */
  static final int MAX_TEXT = 16_384;

  /** Margin added to the time since the previous poll. */
  static final Duration LOOKBACK_MARGIN = Duration.ofSeconds(15);

  /** Polls further apart than this read every row again. */
  static final Duration LOOKBACK_MAX = Duration.ofHours(1);

  /**
   * The digest row: picoseconds divided in SQL (a DECIMAL, read as a double: no unsigned 64-bit
   * overflow in Java), the engine counters in the order of {@link #COUNTERS}, the CPU time last.
   */
  private static final String COLUMNS =
      "SELECT SCHEMA_NAME, DIGEST, COUNT_STAR, SUM_TIMER_WAIT / 1000000000, SUM_ERRORS,"
          + " UNIX_TIMESTAMP(FIRST_SEEN), SUM_LOCK_TIME / 1000000000, SUM_ROWS_AFFECTED,"
          + " SUM_ROWS_SENT, SUM_ROWS_EXAMINED, SUM_CREATED_TMP_DISK_TABLES, SUM_CREATED_TMP_TABLES,"
          + " SUM_SORT_ROWS, SUM_SORT_MERGE_PASSES, SUM_NO_INDEX_USED, SUM_NO_GOOD_INDEX_USED,"
          + " SUM_SELECT_SCAN, SUM_SELECT_FULL_JOIN, SUM_WARNINGS, ";

  /** The engine counters from column 7 on, as {@link #COLUMNS} reads them. */
  private static final List<QueryStatColumn> COUNTERS =
      List.of(
          QueryStatColumn.LOCK_TIME_MS,
          QueryStatColumn.ROWS_AFFECTED,
          QueryStatColumn.ROWS_SENT,
          QueryStatColumn.ROWS_EXAMINED,
          QueryStatColumn.TMP_DISK_TABLES,
          QueryStatColumn.TMP_TABLES,
          QueryStatColumn.SORT_ROWS,
          QueryStatColumn.SORT_MERGE_PASSES,
          QueryStatColumn.NO_INDEX_USED,
          QueryStatColumn.NO_GOOD_INDEX_USED,
          QueryStatColumn.SELECT_SCAN,
          QueryStatColumn.SELECT_FULL_JOIN,
          QueryStatColumn.WARNINGS);

  private static final String WHERE =
      " FROM performance_schema.events_statements_summary_by_digest WHERE ? <= 0 OR LAST_SEEN >="
          + " FROM_UNIXTIME(UNIX_TIMESTAMP() - ?) ORDER BY SUM_TIMER_WAIT DESC";

  static final FixedSql STATS = FixedSql.of(COLUMNS + "NULL" + WHERE);

  static final FixedSql STATS_CPU = FixedSql.of(COLUMNS + "SUM_CPU_TIME / 1000000000" + WHERE);

  private static final String IN =
      " FROM performance_schema.events_statements_summary_by_digest WHERE DIGEST IN ("
          + String.join(", ", Collections.nCopies(TEXT_BATCH, "?"))
          + ")";

  static final FixedSql TEXTS = FixedSql.of("SELECT SCHEMA_NAME, DIGEST, DIGEST_TEXT, NULL" + IN);

  static final FixedSql TEXTS_SAMPLE =
      FixedSql.of("SELECT SCHEMA_NAME, DIGEST, DIGEST_TEXT, QUERY_SAMPLE_TEXT" + IN);

  static final FixedSql UPTIME = FixedSql.of("SHOW GLOBAL STATUS LIKE 'Uptime'");

  MysqlQueryMetricsItem(MysqlTargets targets) {
    super(targets);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(MysqlProbe probe) {
    if (!probe.performanceSchema()) {
      return Capability.unavailable(
          Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF, MysqlHints.performanceSchemaOff(probe));
    }
    if (!probe.performanceSchemaReadable()) {
      return Capability.unavailable(
          Reasons.PRIVILEGE_MISSING, MysqlHints.performanceSchemaGrant(probe));
    }
    if (!probe.consumer(MysqlProbe.STATEMENTS_DIGEST)) {
      return Capability.unavailable(
          Reasons.MYSQL_CONSUMER_DISABLED,
          MysqlHints.consumers(probe, missing(probe, MysqlProbe.STATEMENTS_DIGEST)));
    }
    return Capability.available();
  }

  /** The consumers among {@code wanted} (with the ones they depend on) that are off. */
  static List<String> missing(MysqlProbe probe, String... wanted) {
    List<String> out = new ArrayList<>();
    if (!probe.consumers().contains(MysqlProbe.GLOBAL_INSTRUMENTATION)) {
      out.add(MysqlProbe.GLOBAL_INSTRUMENTATION);
    }
    boolean thread = Arrays.stream(wanted).anyMatch(w -> w.startsWith("events_"));
    if (thread && !probe.consumers().contains(MysqlProbe.THREAD_INSTRUMENTATION)) {
      out.add(MysqlProbe.THREAD_INSTRUMENTATION);
    }
    for (String w : wanted) {
      if (!probe.consumers().contains(w)) {
        out.add(w);
      }
    }
    return out;
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException {
    TargetInfo target = context.target();
    DbmSink sink = context.dbm();
    Instant at = context.clock().instant();
    long lookback;
    synchronized (state) {
      Instant last = state.lastStatsPoll;
      Duration gap = last == null ? null : Duration.between(last, at).plus(LOOKBACK_MARGIN);
      lookback =
          gap == null || gap.isNegative() || gap.compareTo(LOOKBACK_MAX) > 0
              ? 0
              : Math.max(1, gap.toSeconds() + 1);
    }

    boolean cpu = probe.digestColumn("SUM_CPU_TIME");
    List<Raw> raws =
        sql.query(cpu ? STATS_CPU : STATS, SqlSession.MAX_ROWS, Raw::read, lookback, lookback);
    boolean limitHit = raws.size() >= SqlSession.MAX_ROWS;

    Raw overflow = null;
    List<Raw> rows = new ArrayList<>(raws.size());
    for (Raw r : raws) {
      if (r.digest == null) {
        overflow = r;
      } else {
        rows.add(r);
      }
    }

    // Texts the core lacks, in batches.
    Map<String, String[]> texts = new HashMap<>();
    List<String> wanted = new ArrayList<>();
    for (Raw r : rows) {
      if (wanted.size() >= MAX_TEXTS) {
        break;
      }
      if (sink.needsText(target, r.sourceId())) {
        wanted.add(r.digest);
      }
    }
    boolean sample = probe.sampleTexts();
    int textQueries = 0;
    for (int i = 0; i < wanted.size(); i += TEXT_BATCH) {
      if (context.remaining().compareTo(Duration.ofSeconds(1)) < 0) {
        break;
      }
      Object[] params = new Object[TEXT_BATCH];
      List<String> batch = wanted.subList(i, Math.min(wanted.size(), i + TEXT_BATCH));
      for (int j = 0; j < TEXT_BATCH; j++) {
        params[j] = j < batch.size() ? batch.get(j) : null;
      }
      for (String[] t :
          sql.query(
              sample ? TEXTS_SAMPLE : TEXTS,
              Math.min(SqlSession.MAX_ROWS, TEXT_BATCH * 64),
              r -> new String[] {r.getString(1), r.getString(2), r.getString(3), r.getString(4)},
              params)) {
        texts.put(key(t[0], t[1]), t);
      }
      textQueries++;
    }

    List<QueryStatRow> out = new ArrayList<>(rows.size());
    int withText = 0;
    for (Raw r : rows) {
      String[] t = texts.get(r.sourceId());
      Text text = t == null ? null : text(t[2], t[3], probe);
      if (text != null) {
        withText++;
      }
      out.add(r.row(text));
    }

    Instant resetAt = serverStart(sql, at, state);
    // MySQL never evicts digest rows: once the NULL-digest row exists the table is full until a
    // TRUNCATE, and every new statement shape is counted there instead of in a row of its own.
    boolean full = overflow != null;
    synchronized (state) {
      state.lastStatsPoll = at;
    }

    sink.queryStats(
        target,
        new QueryStatPoll(
            at,
            resetAt,
            out,
            limitHit || full,
            List.of(),
            overflow == null ? null : overflow.row(null)));

    Points points = new Points(target.entityId(), at, state.counters);
    if (overflow != null) {
      points.counter("mysql_digest_overflow_calls", "1", overflow.calls);
    }
    if (points.size() > 0) {
      context.metrics().write(points.list());
    }

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("rows", Integer.toString(out.size()));
    facts.put("texts", Integer.toString(withText));
    facts.put("text_queries", Integer.toString(textQueries));
    facts.put("lookback_s", lookback <= 0 ? "all" : Long.toString(lookback));
    facts.put("text_source", sample ? "query_sample_text" : "digest_text");
    if (probe.maxDigestLength() > 0) {
      facts.put("max_digest_length", Long.toString(probe.maxDigestLength()));
    }
    if (full) {
      return ItemResult.warning(
          Reasons.MYSQL_DIGEST_TABLE_FULL, MysqlHints.digestTableFull(probe), null, facts);
    }
    if (limitHit) {
      return ItemResult.warning(
          Reasons.QUERY_STATS_TRUNCATED, Reasons.hint(Reasons.QUERY_STATS_TRUNCATED), null, facts);
    }
    return ItemResult.ok(facts);
  }

  /**
   * When the server started (Argos clock minus {@code Uptime}): the statistics start empty then.
   * Kept within 10 seconds of the previous value, so rounding does not look like a reset.
   */
  static @Nullable Instant serverStart(SqlSession sql, Instant at, MysqlTargets.State state)
      throws SQLException {
    List<String> up = sql.query(UPTIME, 1, r -> r.getString(2));
    if (up.isEmpty() || up.get(0) == null) {
      return null;
    }
    long seconds;
    try {
      seconds = Long.parseLong(up.get(0).strip());
    } catch (NumberFormatException e) {
      return null;
    }
    Instant start = at.minusSeconds(seconds);
    synchronized (state) {
      Instant previous = state.serverStart;
      if (previous != null && Duration.between(previous, start).abs().toSeconds() <= 10) {
        return previous;
      }
      state.serverStart = start;
      return start;
    }
  }

  /**
   * The text of a row: the sample statement when the server kept it whole, else the digest text
   * (normalized by MySQL; the core reads its {@code ?} and {@code ...}).
   */
  static @Nullable Text text(
      @Nullable String digestText, @Nullable String sampleText, MysqlProbe probe) {
    if (sampleText != null && !sampleText.isBlank() && !cut(sampleText, probe.maxSqlTextLength())) {
      return Text.of(sampleText, false);
    }
    if (digestText != null && !digestText.isBlank()) {
      boolean cutDigest =
          digestText.endsWith("...")
              && (probe.maxDigestLength() <= 0 || cut(digestText, probe.maxDigestLength()));
      return Text.of(digestText, cutDigest);
    }
    if (sampleText != null && !sampleText.isBlank()) {
      return Text.of(sampleText, true);
    }
    return null;
  }

  /** Whether the server likely cut a text at {@code limit} bytes. */
  static boolean cut(String text, long limit) {
    if (limit <= 0) {
      return false;
    }
    return text.getBytes(StandardCharsets.UTF_8).length >= limit - 4;
  }

  /** The row key of a digest: {@code schema:digest} (schema empty when none). */
  static String key(@Nullable String schema, @Nullable String digest) {
    return (schema == null ? "" : schema) + ":" + (digest == null ? "" : digest);
  }

  /** A statement text as passed to the core. */
  record Text(String text, boolean truncated) {
    static Text of(String text, boolean truncated) {
      String t = Objects.requireNonNull(MysqlPasswords.redact(text));
      if (t.length() > MAX_TEXT) {
        return new Text(t.substring(0, MAX_TEXT), true);
      }
      return new Text(t, truncated);
    }
  }

  /** One row of {@link #STATS}. */
  record Raw(
      @Nullable String schema,
      @Nullable String digest,
      long calls,
      double totalMs,
      @Nullable Long errors,
      @Nullable Instant firstSeen,
      Map<QueryStatColumn, Double> counters) {

    static Raw read(ResultSet rs) throws SQLException {
      Double seen = Cols.doubleOrNull(rs, 6);
      Map<QueryStatColumn, Double> counters = new EnumMap<>(QueryStatColumn.class);
      for (int i = 0; i < COUNTERS.size(); i++) {
        put(counters, COUNTERS.get(i), Cols.doubleOrNull(rs, 7 + i));
      }
      put(counters, QueryStatColumn.CPU_TIME_MS, Cols.doubleOrNull(rs, 7 + COUNTERS.size()));
      return new Raw(
          rs.getString(1),
          rs.getString(2),
          rs.getLong(3),
          Cols.doubleOrZero(rs, 4),
          Cols.longOrNull(rs, 5),
          seen == null ? null : Instant.ofEpochMilli(Math.round(seen * 1000)),
          counters);
    }

    String sourceId() {
      return key(schema, digest);
    }

    /** Rows of the contract: sent plus affected (MySQL counts them apart). */
    long rows() {
      return Math.round(
          counters.getOrDefault(QueryStatColumn.ROWS_SENT, 0.0)
              + counters.getOrDefault(QueryStatColumn.ROWS_AFFECTED, 0.0));
    }

    QueryStatRow row(@Nullable Text text) {
      return new QueryStatRow(
          sourceId(),
          schema,
          null,
          text == null ? null : text.text(),
          text != null && text.truncated(),
          firstSeen,
          calls,
          totalMs,
          rows(),
          errors,
          counters);
    }

    private static void put(
        Map<QueryStatColumn, Double> extra, QueryStatColumn column, @Nullable Double value) {
      if (value != null && Double.isFinite(value)) {
        extra.put(column, value);
      }
    }
  }
}
