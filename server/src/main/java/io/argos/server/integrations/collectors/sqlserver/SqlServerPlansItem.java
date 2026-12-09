/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.collectors.sqlserver.SqlServerShared.SqlServerTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server item {@value #ID} (docs/21 sections 2 and 3.1, "실행 계획"): the cached plans of
 * expensive and running statements from {@code sys.dm_exec_text_query_plan}. Nothing is executed or
 * compiled: SQL Server keeps the plan it runs, so the plan is the real one, with its {@code
 * query_plan_hash}.
 *
 * <ul>
 *   <li>Candidates: the statements running now, then the recently executed statements with the most
 *       CPU time. The core decides which it wants ({@link DbmSink#wantsPlan}, hourly caps per
 *       statement and per plan); a cut text is never offered (docs/21 section 6).
 *   <li>At most {@value #MAX_PLANS} plans per run and one per second per target (burst 5), plans of
 *       at most {@value SqlServerSql#PLAN_LIMIT_BYTES} bytes (larger ones are skipped and counted).
 *   <li>The plan is Showplan XML as the server returns it ({@link PlanFormat#SQLSERVER_XML}); the
 *       core masks the literals in it ({@code ParameterCompiledValue}, constants in predicates).
 *       The root's {@code StatementSubTreeCost} and {@code StatementEstRows} are read from the
 *       text.
 * </ul>
 */
public final class SqlServerPlansItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_plans";

  /** Plans read per run at most. */
  static final int MAX_PLANS = 10;

  /** Running statements considered per run. */
  static final int RUNNING_CANDIDATES = 20;

  /** Recent statements considered per run. */
  static final int RECENT_CANDIDATES = 40;

  private static final Pattern COST = Pattern.compile("StatementSubTreeCost=\"([0-9.Ee+\\-]+)\"");
  private static final Pattern ROWS = Pattern.compile("StatementEstRows=\"([0-9.Ee+\\-]+)\"");

  /** A new item on {@code shared}. */
  public SqlServerPlansItem(SqlServerShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(60);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(30);
  }

  @Override
  Capability capability(SqlServerProbe probe) {
    return probe.serverState() ? Capability.available() : noServerState(probe);
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    TargetInfo target = context.target();
    SqlServerTargetState st = shared.state(target);
    SqlSession sql = metered(context);
    Map<String, Candidate> candidates = new LinkedHashMap<>();
    for (Candidate c :
        sql.query(
            SqlServerSql.PLAN_CANDIDATES_RUNNING,
            RUNNING_CANDIDATES,
            SqlServerPlansItem::candidate,
            RUNNING_CANDIDATES)) {
      candidates.putIfAbsent(c.sourceId, c);
    }
    int lookback = (int) Math.max(300, defaultInterval().toSeconds() * 2);
    for (Candidate c :
        sql.query(
            SqlServerSql.PLAN_CANDIDATES,
            RECENT_CANDIDATES,
            SqlServerPlansItem::candidate,
            RECENT_CANDIDATES,
            lookback)) {
      candidates.putIfAbsent(c.sourceId, c);
    }
    DbmSink sink = context.dbm();
    int read = 0;
    int tooLarge = 0;
    int notCached = 0;
    int limited = 0;
    for (Candidate c : candidates.values()) {
      if (c.text == null || c.cut || c.text.isBlank()) {
        continue;
      }
      if (read >= MAX_PLANS || runningOut(context)) {
        break;
      }
      if (!sink.wantsPlan(target, c.text)) {
        continue;
      }
      Instant now = context.clock().instant();
      if (!st.plans.tryTake(now)) {
        limited++;
        break;
      }
      List<Object[]> plan =
          sql.query(
              SqlServerSql.PLAN,
              1,
              r -> new Object[] {r.getString(1), r.getLong(2), r.getBoolean(3)},
              SqlServerSql.PLAN_LIMIT_BYTES,
              c.planHandle,
              c.start,
              c.end);
      if (plan.isEmpty() || plan.get(0)[0] == null) {
        if (!plan.isEmpty() && ((Long) plan.get(0)[1]) > SqlServerSql.PLAN_LIMIT_BYTES) {
          tooLarge++;
        } else {
          notCached++;
        }
        continue;
      }
      String xml = (String) plan.get(0)[0];
      sink.plan(
          target,
          new PlanSample(
              now,
              c.sourceId,
              c.text,
              PlanFormat.SQLSERVER_XML,
              xml,
              c.planHash,
              number(COST, xml),
              number(ROWS, xml)));
      read++;
    }
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("candidates", Integer.toString(candidates.size()));
    facts.put("plans", Integer.toString(read));
    if (tooLarge > 0) {
      facts.put("too_large", Integer.toString(tooLarge));
    }
    if (notCached > 0) {
      facts.put("not_cached", Integer.toString(notCached));
    }
    if (limited > 0) {
      facts.put("rate_limited", "true");
    }
    return ItemResult.ok(facts);
  }

  /** The first number of a plan attribute (the root statement's), or null. */
  static @Nullable Double number(Pattern attribute, String xml) {
    Matcher m = attribute.matcher(xml);
    if (!m.find()) {
      return null;
    }
    try {
      double v = Double.parseDouble(m.group(1));
      return Double.isFinite(v) ? v : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** The root cost of a Showplan XML document (tests). */
  static @Nullable Double cost(String xml) {
    return number(COST, xml);
  }

  /** The root row estimate of a Showplan XML document (tests). */
  static @Nullable Double rows(String xml) {
    return number(ROWS, xml);
  }

  private static Candidate candidate(ResultSet r) throws SQLException {
    byte[] queryHash = r.getBytes(1);
    byte[] planHandle = r.getBytes(2);
    int start = r.getInt(3);
    String sourceId = SqlServerRows.sourceId(queryHash, planHandle, start);
    String text = r.getString(6);
    return new Candidate(
        sourceId == null ? "nohash:" + start : sourceId,
        planHandle,
        start,
        r.getInt(4),
        SqlServerRows.hex(r.getBytes(5)),
        SqlServerRows.cut(text, SqlServerSql.TEXT_LIMIT),
        SqlServerRows.wasCut(text, SqlServerSql.TEXT_LIMIT));
  }

  /** A statement that may get its plan read. */
  @SuppressWarnings("ArrayRecordComponent") // a JDBC parameter, never compared or hashed
  private record Candidate(
      String sourceId,
      byte @Nullable [] planHandle,
      int start,
      int end,
      @Nullable String planHash,
      @Nullable String text,
      boolean cut) {}
}
