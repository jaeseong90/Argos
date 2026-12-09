/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * {@code pg_plans} (docs/21 section 3.1, "실행 계획"): estimated plans ({@code EXPLAIN} without {@code
 * ANALYZE}: nothing runs) of the statements of the connected database, through the setup's {@code
 * argos.explain_statement(text)}, which plans as the role {@code argos_explain} and refuses
 * anything but one plain query. Candidates: statements running now in the connected database (their
 * text with literals; from 16 also with {@code $n}, planned with {@code GENERIC_PLAN}) and, from
 * 16, the normalized texts of the database's top statements kept by {@code pg_query_metrics}. The
 * core decides which statements need a plan ({@link DbmSink#wantsPlan}); this item spends at most
 * one plan a second per target (bursts of {@value #BURST}), skips texts the database cut and plans
 * over {@value #MAX_PLAN} characters, and stops when the run's budget runs short. An error of one
 * statement is counted by SQLSTATE only, never with its message (it may quote the text).
 */
public final class PostgresPlansItem extends PostgresItem {

  /** The item id. */
  public static final String ID = "pg_plans";

  /** Plans a target may take at once. */
  public static final int BURST = 5;

  /** Longest plan kept (characters of the JSON). */
  public static final int MAX_PLAN = 262_144;

  /** Running statements read per run. */
  static final int MAX_CANDIDATES = 100;

  /**
   * Time a run keeps for one more plan. Every statement's timeout is capped at what is left of the
   * run's budget (half the interval: 5 seconds at the 10-second minimum), so a plan started with
   * this much left ends with the run; the explain function asks for 2 seconds itself. A reserve
   * longer than the budget would leave a short interval without any plan.
   */
  static final Duration RESERVE = Duration.ofSeconds(2);

  private static final Pattern TOTAL_COST = Pattern.compile("\"Total Cost\":\\s*([0-9.eE+-]+)");

  private static final Pattern PLAN_ROWS = Pattern.compile("\"Plan Rows\":\\s*([0-9.eE+-]+)");

  // Columns: usesysid, datid, query_id, text (cut at the guard's limit + 1), text bytes.
  private static final FixedSql RUNNING_14 =
      FixedSql.of(
          "SELECT a.usesysid::bigint, a.datid::bigint, a.query_id, left(a.query, 32769),"
              + " octet_length(a.query) FROM pg_stat_activity a"
              + " WHERE a.datname = current_database() AND a.state = 'active'"
              + " AND a.backend_type = 'client backend' AND a.pid <> pg_backend_pid()"
              + " ORDER BY a.query_start LIMIT 100");

  private static final FixedSql RUNNING_10 =
      FixedSql.of(
          "SELECT a.usesysid::bigint, a.datid::bigint, NULL::bigint, left(a.query, 32769),"
              + " octet_length(a.query) FROM pg_stat_activity a"
              + " WHERE a.datname = current_database() AND a.state = 'active'"
              + " AND a.backend_type = 'client backend' AND a.pid <> pg_backend_pid()"
              + " ORDER BY a.query_start LIMIT 100");

  private static final FixedSql RUNNING_96 =
      FixedSql.of(
          "SELECT a.usesysid::bigint, a.datid::bigint, NULL::bigint, left(a.query, 32769),"
              + " octet_length(a.query) FROM pg_stat_activity a"
              + " WHERE a.datname = current_database() AND a.state = 'active'"
              + " AND a.query NOT LIKE 'autovacuum:%' AND a.pid <> pg_backend_pid()"
              + " ORDER BY a.query_start LIMIT 100");

  private static final FixedSql RUNNING_96_WRAPPER =
      FixedSql.of(
          "SELECT a.usesysid::bigint, a.datid::bigint, NULL::bigint, left(a.query, 32769),"
              + " octet_length(a.query) FROM argos.pg_stat_activity() a"
              + " WHERE a.datname = current_database() AND a.state = 'active'"
              + " AND a.query NOT LIKE 'autovacuum:%' AND a.pid <> pg_backend_pid()"
              + " ORDER BY a.query_start LIMIT 100");

  private static final Pattern REFUSAL = Pattern.compile("argos: refused \\(([a-z_]{1,40})\\)");

  private static final FixedSql EXPLAIN = FixedSql.of("SELECT argos.explain_statement(?)::text");

  private static final FixedSql CAN_EXPLAIN =
      FixedSql.of(
          "SELECT CASE WHEN to_regprocedure('argos.explain_statement(text)') IS NULL THEN false"
              + " ELSE has_function_privilege('argos.explain_statement(text)', 'EXECUTE')"
              + " AND has_schema_privilege('argos', 'USAGE') END");

  /** Creates the item. */
  public PostgresPlansItem(PostgresShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(30);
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
  Capability capability(PostgresProbe p) {
    PostgresProbe.Helper h = p.explain();
    if (h == null) {
      return Capability.unavailable(
          Reasons.PG_EXPLAIN_FUNCTION_MISSING, PostgresHints.explainMissing(p));
    }
    if (unsafe(h)) {
      return Capability.unavailable(
          Reasons.PG_EXPLAIN_FUNCTION_UNSAFE, PostgresHints.explainUnsafe(p, h));
    }
    if (!h.executable()) {
      return Capability.unavailable(Reasons.PRIVILEGE_MISSING, PostgresHints.explainGrant(p));
    }
    if (!p.seesAllSessions()) {
      return Capability.degraded(Reasons.PG_MONITOR_MISSING, PostgresHints.monitor(p));
    }
    if (p.trackActivityQuerySize() < PostgresProbe.RECOMMENDED_QUERY_SIZE) {
      return Capability.degraded(Reasons.PG_QUERY_SIZE_SMALL, PostgresHints.querySize(p));
    }
    return Capability.available();
  }

  /**
   * Whether the explain function is not one Argos calls: owned by a superuser (it would plan as
   * one), not SECURITY DEFINER, without a fixed search_path, or callable by everyone.
   */
  static boolean unsafe(PostgresProbe.Helper h) {
    return h.ownerSuper() || !h.securityDefiner() || !h.fixedSearchPath() || h.publicExecute();
  }

  @Override
  @Nullable ItemResult lost(SQLException e, PostgresProbe probe) {
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    String detail = "SQLSTATE " + state;
    return switch (state) {
      case "42883", "3F000" ->
          ItemResult.warning(
              Reasons.PG_EXPLAIN_FUNCTION_MISSING,
              PostgresHints.explainMissing(probe),
              detail,
              Map.of());
      case "42501" ->
          ItemResult.warning(
              Reasons.PRIVILEGE_MISSING,
              probe.v96() ? PostgresHints.privilege(probe) : PostgresHints.explainGrant(probe),
              detail,
              Map.of());
      default -> super.lost(e, probe);
    };
  }

  /** The running-statements statement for the server. */
  static FixedSql runningSql(PostgresProbe p) {
    if (p.v96()) {
      return p.wrapper(PostgresProbe.ACTIVITY_96) ? RUNNING_96_WRAPPER : RUNNING_96;
    }
    return p.versionNum() >= 140_000 ? RUNNING_14 : RUNNING_10;
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    TargetInfo target = context.target();
    DbmSink sink = context.dbm();
    int cutAt = Math.max(1, probe.trackActivityQuerySize() - 1);

    List<Candidate> candidates = new ArrayList<>();
    int cut = 0;
    for (Object[] r :
        sql.query(
            runningSql(probe),
            MAX_CANDIDATES,
            rs ->
                new Object[] {
                  rs.getLong(1),
                  rs.getLong(2),
                  Cols.longOrNull(rs, 3),
                  rs.getString(4),
                  rs.getLong(5)
                })) {
      String text = (String) r[3];
      long bytes = (Long) r[4];
      if (text == null || text.isBlank()) {
        continue;
      }
      if (bytes >= cutAt || text.length() > PostgresExplainGuard.MAX_LENGTH) {
        cut++;
        continue;
      }
      Long queryId = (Long) r[2];
      String sourceId =
          queryId == null || queryId == 0L
              ? null
              : PostgresQueryMetricsItem.key((Long) r[0], (Long) r[1], queryId);
      candidates.add(new Candidate(sourceId, text));
    }
    if (probe.versionNum() >= 160_000) {
      for (Map.Entry<String, String> e : state.texts.newestFirst()) {
        candidates.add(new Candidate(e.getKey(), e.getValue()));
      }
    }

    Set<String> seen = new HashSet<>();
    Map<String, Integer> refused = new LinkedHashMap<>();
    Map<String, Integer> errors = new LinkedHashMap<>();
    int explained = 0;
    int notWanted = 0;
    int rateLimited = 0;
    int tooLarge = 0;
    int denied = 0;
    for (Candidate c : candidates) {
      if (!seen.add(c.text())) {
        continue;
      }
      String why = PostgresExplainGuard.refusal(c.text(), probe.versionNum());
      if (why != null) {
        refused.merge(why, 1, Integer::sum);
        continue;
      }
      if (!sink.wantsPlan(target, c.text())) {
        notWanted++;
        continue;
      }
      if (context.remaining().compareTo(RESERVE) < 0) {
        rateLimited++;
        break;
      }
      if (!state.explains.tryTake(context.clock().instant())) {
        rateLimited++;
        break;
      }
      String plan;
      try {
        List<String> out = sql.query(EXPLAIN, 1, rs -> rs.getString(1), c.text());
        plan = out.isEmpty() ? null : out.get(0);
      } catch (SQLException e) {
        if (PostgresProbe.broken(e)) {
          throw e;
        }
        String st = e.getSQLState() == null ? "" : e.getSQLState();
        if ("42883".equals(st) || "3F000".equals(st) || "42501".equals(st)) {
          if (!executable(sql)) {
            // the function, its schema or EXECUTE on it is gone: read the probe again next run
            state.probe = null;
            String detail = "SQLSTATE " + st;
            return "42501".equals(st)
                ? ItemResult.warning(
                    Reasons.PRIVILEGE_MISSING, PostgresHints.explainGrant(probe), detail, Map.of())
                : ItemResult.warning(
                    Reasons.PG_EXPLAIN_FUNCTION_MISSING,
                    PostgresHints.explainMissing(probe),
                    detail,
                    Map.of());
          }
        }
        if ("P0001".equals(st)) {
          refused.merge(refusalCode(e.getMessage()), 1, Integer::sum);
        } else if ("42501".equals(st)) {
          // argos_explain may not read a table of the statement
          denied++;
        } else {
          // includes 42883 of the statement itself (an unknown function or argument types)
          errors.merge(st.isEmpty() ? "unknown" : st, 1, Integer::sum);
        }
        continue;
      }
      if (plan == null || plan.isEmpty()) {
        errors.merge("empty", 1, Integer::sum);
        continue;
      }
      if (plan.length() > MAX_PLAN) {
        tooLarge++;
        continue;
      }
      sink.plan(
          target,
          new PlanSample(
              context.clock().instant(),
              c.sourceId(),
              c.text(),
              PlanFormat.POSTGRESQL_JSON,
              plan,
              null,
              first(TOTAL_COST, plan),
              first(PLAN_ROWS, plan)));
      explained++;
    }

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("candidates", Integer.toString(seen.size()));
    facts.put("explained", Integer.toString(explained));
    if (notWanted > 0) {
      facts.put("not_needed", Integer.toString(notWanted));
    }
    if (rateLimited > 0) {
      facts.put("deferred", Integer.toString(rateLimited));
    }
    if (cut > 0) {
      facts.put("texts_cut", Integer.toString(cut));
    }
    if (tooLarge > 0) {
      facts.put("plans_too_large", Integer.toString(tooLarge));
    }
    if (denied > 0) {
      facts.put("tables_denied", Integer.toString(denied));
    }
    int refusedTotal = 0;
    for (Map.Entry<String, Integer> e : refused.entrySet()) {
      refusedTotal += e.getValue();
      if (facts.size() < 12) {
        facts.put("refused_" + e.getKey(), Integer.toString(e.getValue()));
      }
    }
    int errorTotal = 0;
    StringBuilder states = new StringBuilder();
    for (Map.Entry<String, Integer> e : errors.entrySet()) {
      errorTotal += e.getValue();
      if (states.length() < 200) {
        if (states.length() > 0) {
          states.append(',');
        }
        states.append(e.getKey()).append('=').append(e.getValue());
      }
    }
    if (refusedTotal > 0) {
      facts.put("refused", Integer.toString(refusedTotal));
    }
    if (errorTotal > 0) {
      facts.put("errors", Integer.toString(errorTotal));
      facts.put("error_states", states.toString());
    }
    if (denied > 0 && explained == 0) {
      return ItemResult.warning(
          Reasons.PRIVILEGE_MISSING, explainTables(probe), "SQLSTATE 42501", facts);
    }
    return ItemResult.ok(facts);
  }

  /** What to grant when argos_explain may not read the tables of the statements. */
  static String explainTables(PostgresProbe p) {
    if (p.versionNum() >= 140_000) {
      return (p.rds() ? "As the master user (rds_superuser), run" : "As a superuser, run")
          + ": GRANT pg_read_all_data TO "
          + PostgresInstallSql.EXPLAIN_ROLE
          + "; (EXPLAIN needs SELECT on the tables it plans).";
    }
    return (p.rds() ? "As the master user (rds_superuser), run" : "As a superuser, run")
        + " in database "
        + PostgresHints.ident(p.database())
        + ", for each application schema: GRANT USAGE ON SCHEMA <schema> TO "
        + PostgresInstallSql.EXPLAIN_ROLE
        + "; GRANT SELECT ON ALL TABLES IN SCHEMA <schema> TO "
        + PostgresInstallSql.EXPLAIN_ROLE
        + "; (EXPLAIN needs SELECT on the tables it plans).";
  }

  /** The function's refusal code ({@code argos: refused (<code>)}), never other message text. */
  static String refusalCode(@Nullable String message) {
    if (message != null) {
      Matcher m = REFUSAL.matcher(message);
      if (m.find()) {
        return m.group(1);
      }
    }
    return "function";
  }

  private static boolean executable(SqlSession sql) throws SQLException {
    List<Boolean> r = sql.query(CAN_EXPLAIN, 1, rs -> rs.getBoolean(1));
    return !r.isEmpty() && Boolean.TRUE.equals(r.get(0));
  }

  private static @Nullable Double first(Pattern p, String plan) {
    Matcher m = p.matcher(plan);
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

  private record Candidate(@Nullable String sourceId, String text) {}
}
