/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.oracle.OracleShared.OracleTargetState;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle item {@value #ID} (docs/21 sections 2 and 3.1, "실행 계획"): the cached plans of the
 * statements with the most elapsed time from {@code V$SQL_PLAN}, every 60 seconds. Nothing is
 * explained or run (no {@code EXPLAIN PLAN}, no {@code DBMS_XPLAN}); the plan is the one the
 * statement ran with ({@code PLAN_HASH_VALUE}), so a plan change shows as a new plan of the same
 * statement.
 *
 * <ul>
 *   <li>The rows of the first child cursor with that plan, rendered as a JSON array of objects
 *       keyed by the {@code V$SQL_PLAN} column names ({@link PlanFormat#ORACLE_ROWS_JSON}); the
 *       predicates are raw (the core masks their literals).
 *   <li>Only statements the core wants a plan for now ({@link DbmSink#wantsPlan}: hourly caps), at
 *       most {@value #MAX_PLANS} per run and one per second per target.
 * </ul>
 */
public final class OraclePlansItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_plans";

  /** Plans read per run at most. */
  static final int MAX_PLANS = 10;

  /** Candidates considered per run. */
  static final int CANDIDATES = 50;

  /** Plan rows read per plan at most. */
  static final int MAX_PLAN_ROWS = 1_000;

  /** A new item on {@code shared}. */
  public OraclePlansItem(OracleShared shared) {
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
  List<String> views() {
    return List.of("V$SQLSTATS", "V$SQL_PLAN");
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    OracleProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    TargetInfo target = context.target();
    OracleTargetState st = shared.state(target);
    SqlSession sql = metered(context);
    long lookback = Math.max(300, defaultInterval().toSeconds() * 2);
    record Candidate(String sqlId, long plan, @Nullable String text, @Nullable Integer conId) {}
    List<Candidate> candidates =
        sql.query(
            probe.containerColumns() ? OracleSql.PLAN_CANDIDATES_12 : OracleSql.PLAN_CANDIDATES_11,
            CANDIDATES,
            r -> {
              Long con = Cols.longOrNull(r, 4);
              return new Candidate(
                  r.getString(1),
                  r.getLong(2),
                  r.getString(3),
                  con == null ? null : con.intValue());
            },
            lookback,
            CANDIDATES);
    DbmSink sink = context.dbm();
    int read = 0;
    int gone = 0;
    boolean limited = false;
    for (Candidate c : candidates) {
      if (c.sqlId == null
          || c.text == null
          || c.text.isBlank()
          || wasCut(c.text, OracleSql.TEXT_LIMIT)) {
        continue;
      }
      if (read >= MAX_PLANS || runningOut(context)) {
        break;
      }
      String text = java.util.Objects.requireNonNull(cut(c.text, OracleSql.TEXT_LIMIT));
      if (!sink.wantsPlan(target, text)) {
        continue;
      }
      Instant now = context.clock().instant();
      if (!st.plans.tryTake(now)) {
        limited = true;
        break;
      }
      List<Map<String, Object>> rows =
          sql.query(
              OracleSql.PLAN,
              MAX_PLAN_ROWS,
              OraclePlansItem::planRow,
              c.sqlId,
              c.plan,
              c.sqlId,
              c.plan);
      if (rows.isEmpty()) {
        gone++;
        continue;
      }
      // the SELECT STATEMENT line has the cost but no cardinality: the first line that has each
      Double cost = first(rows, "COST");
      Double cardinality = first(rows, "CARDINALITY");
      sink.plan(
          target,
          new PlanSample(
              now,
              sourceId(c.sqlId, c.plan, c.conId),
              text,
              PlanFormat.ORACLE_ROWS_JSON,
              json(rows),
              Long.toString(c.plan),
              cost,
              cardinality));
      read++;
    }
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("candidates", Integer.toString(candidates.size()));
    facts.put("plans", Integer.toString(read));
    if (gone > 0) {
      facts.put("not_cached", Integer.toString(gone));
    }
    if (limited) {
      facts.put("rate_limited", "true");
    }
    return ItemResult.ok(facts);
  }

  /** The first value of a numeric column in plan order (the root line first), or null. */
  static @Nullable Double first(List<Map<String, Object>> rows, String column) {
    for (Map<String, Object> row : rows) {
      if (row.get(column) instanceof Number n) {
        return n.doubleValue();
      }
    }
    return null;
  }

  /** One {@code V$SQL_PLAN} row by column name (numbers as numbers, nulls left out). */
  static Map<String, Object> planRow(ResultSet r) throws SQLException {
    ResultSetMetaData md = r.getMetaData();
    Map<String, Object> row = new LinkedHashMap<>();
    for (int i = 1; i <= md.getColumnCount(); i++) {
      String name = md.getColumnLabel(i).toUpperCase(Locale.ROOT);
      int type = md.getColumnType(i);
      if (type == Types.NUMERIC
          || type == Types.DECIMAL
          || type == Types.INTEGER
          || type == Types.BIGINT
          || type == Types.DOUBLE
          || type == Types.FLOAT) {
        double v = r.getDouble(i);
        if (!r.wasNull() && Double.isFinite(v)) {
          row.put(name, v == Math.rint(v) && Math.abs(v) < 1e15 ? (Object) (long) v : (Object) v);
        }
      } else {
        String v = r.getString(i);
        if (v != null) {
          row.put(name, v);
        }
      }
    }
    return row;
  }

  /** The rows as a JSON array of objects. */
  static String json(List<Map<String, Object>> rows) {
    StringBuilder sb = new StringBuilder(rows.size() * 200);
    sb.append('[');
    for (int i = 0; i < rows.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('{');
      boolean first = true;
      for (Map.Entry<String, Object> e : rows.get(i).entrySet()) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        string(sb, e.getKey());
        sb.append(':');
        Object v = e.getValue();
        if (v instanceof Number) {
          sb.append(v);
        } else {
          string(sb, String.valueOf(v));
        }
      }
      sb.append('}');
    }
    return sb.append(']').toString();
  }

  private static void string(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20 || c == 0x2028 || c == 0x2029) {
            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    sb.append('"');
  }
}
