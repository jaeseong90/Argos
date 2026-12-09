/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * {@code mysql_plans} (docs/21 sections 2 and 3.1): {@code EXPLAIN FORMAT=JSON} of the heaviest
 * recent SELECT statements, through the procedures of the setup SQL ({@link MysqlInstallSql}): the
 * statement is never executed, only planned, and only by the procedure's owner, which may read the
 * schema but run no stored function.
 *
 * <ul>
 *   <li>Candidates: on MySQL 8.0.3+ the sample statement of each digest ({@code QUERY_SAMPLE_TEXT},
 *       literals included) of the digests that ran in the last hour, heaviest first; on 5.6, 5.7
 *       and MariaDB (and as a fallback) the recent statements of {@code
 *       events_statements_history_long} or {@code events_statements_history}, slowest first.
 *   <li>A candidate is explained when {@link MysqlExplainGuard} accepts it (one plain SELECT), the
 *       server did not cut its text, its schema has an EXPLAIN procedure, its EXPLAIN did not fail
 *       in the last hour, the core wants a plan of it ({@link DbmSink#wantsPlan}) and the target's
 *       rate limit (one per second on average) has a token.
 *   <li>A failed EXPLAIN (a refused statement, a dropped table, a timeout) is noted by its error
 *       code only: MySQL's message can quote the statement with its literals.
 *   <li>The plan is kept in the JSON format the server gives: the setup SQL asks for version 1 on
 *       8.3 and later, but a procedure made without that step (MariaDB's, an older Argos's, or one
 *       an administrator changed) on a server whose {@code explain_json_format_version} is 2 (the
 *       default of 9.x) gives version 2; both are read ({@link MysqlPlanJson}: cost of both, row
 *       estimate of version 2).
 * </ul>
 */
final class MysqlPlansItem extends MysqlItem {

  /** The item id. */
  static final String ID = "mysql_plans";

  /** Most EXPLAIN calls per run. */
  static final int MAX_EXPLAINS = 10;

  /** Most candidates looked at per run. */
  static final int MAX_CANDIDATES = 50;

  /** Recent digests considered (seconds). */
  static final int WINDOW_SECONDS = 3_600;

  /** The sample statements of recent digests, heaviest first (MySQL 8.0.3+). */
  static final FixedSql SAMPLES =
      FixedSql.of(
          "SELECT SCHEMA_NAME, DIGEST, QUERY_SAMPLE_TEXT FROM"
              + " performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME IS NOT"
              + " NULL AND DIGEST IS NOT NULL AND QUERY_SAMPLE_TEXT IS NOT NULL AND LAST_SEEN >="
              + " FROM_UNIXTIME(UNIX_TIMESTAMP() - ?) ORDER BY SUM_TIMER_WAIT DESC");

  /** The recent statements of each thread, slowest first. */
  static final FixedSql HISTORY =
      FixedSql.of(
          "SELECT CURRENT_SCHEMA, DIGEST, SQL_TEXT FROM performance_schema.events_statements_history"
              + " WHERE CURRENT_SCHEMA IS NOT NULL AND DIGEST IS NOT NULL AND SQL_TEXT IS NOT NULL"
              + " ORDER BY TIMER_WAIT DESC");

  /** The recent statements of the server, slowest first. */
  static final FixedSql HISTORY_LONG =
      FixedSql.of(
          "SELECT CURRENT_SCHEMA, DIGEST, SQL_TEXT FROM"
              + " performance_schema.events_statements_history_long WHERE CURRENT_SCHEMA IS NOT NULL"
              + " AND DIGEST IS NOT NULL AND SQL_TEXT IS NOT NULL ORDER BY TIMER_WAIT DESC");

  /** The EXPLAIN router of the setup SQL. */
  static final FixedSql EXPLAIN = FixedSql.of("CALL argos.explain_statement(?, ?)");

  private static final Pattern QUERY_COST =
      Pattern.compile("\"query_cost\"\\s*:\\s*\"?([0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");

  MysqlPlansItem(MysqlTargets targets) {
    super(targets);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofMinutes(1);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(30);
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
    if (!probe.explainRouter() || probe.explainSchemas().isEmpty()) {
      return Capability.unavailable(
          Reasons.MYSQL_EXPLAIN_PROCEDURE_MISSING, MysqlHints.explainMissing(probe));
    }
    if (!probe.sampleTexts() && !historyOn(probe)) {
      return Capability.unavailable(
          Reasons.MYSQL_CONSUMER_DISABLED,
          MysqlHints.consumers(
              probe, MysqlQueryMetricsItem.missing(probe, MysqlProbe.STATEMENTS_HISTORY)));
    }
    if (probe.textLengthShort()) {
      return Capability.degraded(
          Reasons.MYSQL_TEXT_LENGTH_SHORT, MysqlHints.textLengthShort(probe));
    }
    return Capability.available();
  }

  private static boolean historyOn(MysqlProbe probe) {
    return probe.consumer(MysqlProbe.STATEMENTS_HISTORY)
        || probe.consumer(MysqlProbe.STATEMENTS_HISTORY + "_long");
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException {
    TargetInfo target = context.target();
    DbmSink sink = context.dbm();
    List<Candidate> candidates = candidates(sql, probe);

    int explained = 0;
    int refused = 0;
    int notPrepared = 0;
    int cut = 0;
    int known = 0;
    int rateLimited = 0;
    Map<String, Integer> errors = new TreeMap<>();
    for (Candidate c : candidates) {
      if (explained + errors.values().stream().mapToInt(Integer::intValue).sum() >= MAX_EXPLAINS
          || context.remaining().compareTo(Duration.ofSeconds(2)) < 0) {
        break;
      }
      Instant now = context.clock().instant();
      String statement = MysqlExplainGuard.withoutLeadingComments(c.text);
      if (!MysqlExplainGuard.explainable(statement)) {
        refused++;
        continue;
      }
      if (MysqlQueryMetricsItem.cut(c.text, probe.maxSqlTextLength())) {
        cut++;
        continue;
      }
      if (!probe.explainIn(c.schema)) {
        notPrepared++;
        continue;
      }
      if (state.explainFailedRecently(c.sourceId(), now) || !sink.wantsPlan(target, statement)) {
        known++;
        continue;
      }
      if (!state.explains.tryTake(now)) {
        rateLimited++;
        break;
      }
      List<String> plan;
      try {
        plan = sql.query(EXPLAIN, 1, r -> r.getString(1), c.schema, statement);
      } catch (SQLException e) {
        MysqlProbe.rethrowBroken(e);
        state.explainFailed(c.sourceId(), now);
        errors.merge(Integer.toString(e.getErrorCode()), 1, Integer::sum);
        continue;
      }
      if (plan.isEmpty() || plan.get(0) == null || plan.get(0).isBlank()) {
        state.explainFailed(c.sourceId(), now);
        errors.merge("empty", 1, Integer::sum);
        continue;
      }
      String json = plan.get(0);
      MysqlPlanJson.Estimates estimates = MysqlPlanJson.estimates(json);
      sink.plan(
          target,
          new PlanSample(
              context.clock().instant(),
              c.sourceId(),
              statement,
              PlanFormat.MYSQL_JSON,
              json,
              null,
              estimates.cost(),
              estimates.rows()));
      explained++;
    }

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("candidates", Integer.toString(candidates.size()));
    facts.put("explained", Integer.toString(explained));
    facts.put("refused", Integer.toString(refused));
    facts.put("schema_not_prepared", Integer.toString(notPrepared));
    facts.put("cut_by_server", Integer.toString(cut));
    facts.put("not_wanted", Integer.toString(known));
    if (rateLimited > 0) {
      facts.put("rate_limited", "true");
    }
    if (!errors.isEmpty()) {
      StringBuilder sb = new StringBuilder();
      errors.forEach(
          (k, v) -> sb.append(sb.length() == 0 ? "" : ",").append(k).append(':').append(v));
      facts.put("explain_errors", sb.toString());
    }
    facts.put("source", probe.sampleTexts() ? "query_sample_text" : "statements_history");
    return ItemResult.ok(facts);
  }

  /** The candidates of this run, heaviest or slowest first, one per digest and schema. */
  static List<Candidate> candidates(SqlSession sql, MysqlProbe probe) throws SQLException {
    List<Candidate> raw = new ArrayList<>();
    if (probe.sampleTexts()) {
      raw.addAll(
          sql.query(
              SAMPLES,
              MAX_CANDIDATES,
              r -> new Candidate(r.getString(1), r.getString(2), r.getString(3)),
              WINDOW_SECONDS));
    }
    if (raw.isEmpty() && historyOn(probe)) {
      FixedSql history =
          probe.consumer(MysqlProbe.STATEMENTS_HISTORY + "_long") ? HISTORY_LONG : HISTORY;
      raw.addAll(
          sql.query(
              history,
              SqlSession.MAX_ROWS,
              r -> new Candidate(r.getString(1), r.getString(2), r.getString(3))));
    }
    Map<String, Candidate> unique = new LinkedHashMap<>();
    for (Candidate c : raw) {
      if (c.schema != null && c.digest != null && c.text != null) {
        unique.putIfAbsent(c.sourceId(), c);
      }
      if (unique.size() >= MAX_CANDIDATES) {
        break;
      }
    }
    return List.copyOf(unique.values());
  }

  /** The optimizer's total cost of the plan's outermost query block, or null. */
  static @Nullable Double queryCost(String json) {
    Matcher m = QUERY_COST.matcher(json);
    if (!m.find()) {
      return null;
    }
    try {
      return Double.parseDouble(m.group(1));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** A statement to explain. */
  record Candidate(@Nullable String schema, @Nullable String digest, @Nullable String text) {
    String sourceId() {
      return MysqlQueryMetricsItem.key(schema, digest);
    }
  }
}
