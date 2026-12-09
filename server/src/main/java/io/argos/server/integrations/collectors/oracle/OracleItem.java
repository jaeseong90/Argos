/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.CostBudget;
import io.argos.server.integrations.collectors.oracle.OracleShared.OracleTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What every Oracle item does the same way: the probe and its capabilities (the views each item
 * reads, {@link #views()}), the target's cost budget (docs/21 section 3.3) and the metered session.
 */
abstract class OracleItem implements CollectionItem {

  /** ORA-00942 table or view does not exist (also: no privilege on it). */
  static final int ORA_942 = 942;

  /** ORA-01031 insufficient privileges. */
  static final int ORA_1031 = 1031;

  /** The shared per-target state. */
  final OracleShared shared;

  OracleItem(OracleShared shared) {
    this.shared = Objects.requireNonNull(shared, "shared");
  }

  @Override
  public final Set<Vendor> vendors() {
    return Set.of(Vendor.ORACLE);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  /** The allowed views the item cannot work without. */
  abstract List<String> views();

  @Override
  public final Capability check(SqlSession session, TargetInfo target) throws SQLException {
    OracleProbe probe;
    try {
      probe = shared.probe(session, target, false);
    } catch (SQLException e) {
      if (e.getErrorCode() == ORA_942 || e.getErrorCode() == ORA_1031) {
        return Capability.unavailable(
            Reasons.ORACLE_VIEW_ACCESS_MISSING,
            Reasons.hint(Reasons.ORACLE_VIEW_ACCESS_MISSING) + " Missing: V$INSTANCE, V$DATABASE.");
      }
      throw e;
    }
    List<String> missing = probe.missing(views());
    if (!missing.isEmpty()) {
      return Capability.unavailable(
          Reasons.ORACLE_VIEW_ACCESS_MISSING,
          Reasons.hint(Reasons.ORACLE_VIEW_ACCESS_MISSING)
              + " Missing: "
              + String.join(", ", missing)
              + ".");
    }
    return capability(probe);
  }

  /** The capability of this item once its views are readable. */
  Capability capability(OracleProbe probe) {
    return Capability.available();
  }

  /** The probe of the last check (read now when there is none yet). */
  final OracleProbe probe(CollectionContext context) throws SQLException {
    OracleProbe p = shared.state(context.target()).probe;
    return p != null ? p : shared.probe(context.sql(), context.target(), true);
  }

  /**
   * The cost budget's verdict for this run: null to run (the run is noted), or the {@code
   * collection_throttled} warning.
   */
  final @Nullable ItemResult throttled(CollectionContext context) {
    OracleTargetState st = shared.state(context.target());
    Instant now = context.clock().instant();
    CostBudget budget = st.budget;
    if (!budget.due(id(), now)) {
      return ItemResult.warning(
          Reasons.COLLECTION_THROTTLED,
          Reasons.hint(Reasons.COLLECTION_THROTTLED),
          "monitoring queries took "
              + budget.usedMillis(now)
              + " ms of the "
              + CostBudget.budgetMillis()
              + " ms budget in the last "
              + CostBudget.WINDOW.toMinutes()
              + " minutes",
          Map.of("stretch", Integer.toString(budget.stretch(now))));
    }
    budget.ran(id(), now);
    return null;
  }

  /** The context's session, with every statement's time added to the target's budget. */
  final SqlSession metered(CollectionContext context) {
    return shared.state(context.target()).budget.meter(context.sql(), context.clock());
  }

  /** Whether the time left of the run is below a quarter of its budget. */
  static boolean runningOut(CollectionContext context) {
    return context.remaining().compareTo(context.budget().dividedBy(4)) < 0;
  }

  /** The key of a statement row: {@code <sql_id>:<plan_hash_value>[:<con_id>]}. */
  static @Nullable String sourceId(
      @Nullable String sqlId, @Nullable Long planHash, @Nullable Integer conId) {
    if (sqlId == null) {
      return null;
    }
    String key = sqlId + ":" + (planHash == null ? 0 : planHash);
    return conId == null ? key : key + ":" + conId;
  }

  /** A text cut to {@code limit} characters (the statements read one more to tell). */
  static @Nullable String cut(@Nullable String text, int limit) {
    if (text == null) {
      return null;
    }
    return redact(text.length() > limit ? text.substring(0, limit) : text);
  }

  private static final java.util.regex.Pattern IDENTIFIED_BY =
      java.util.regex.Pattern.compile("(?i)\\b(IDENTIFIED\\s+BY\\s+)(\"[^\"]*\"?|[^\\s;]+)");

  private static final java.util.regex.Pattern REPLACE_OLD =
      java.util.regex.Pattern.compile(
          "(?i)(\\bIDENTIFIED\\s+BY\\s+\\*\\*\\*\\*\\s+REPLACE\\s+)(\"[^\"]*\"?|[^\\s;]+)");

  /**
   * The text with the passwords of {@code IDENTIFIED BY ...} (CREATE or ALTER USER, CREATE DATABASE
   * LINK, SET ROLE) and the old password of {@code REPLACE ...} replaced by {@code ****}: the
   * shared pool keeps such statements as written, and a password never leaves the collector, masked
   * or not.
   */
  static @Nullable String redact(@Nullable String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    if (!text.toUpperCase(java.util.Locale.ROOT).contains("IDENTIFIED")) {
      return text;
    }
    String out = IDENTIFIED_BY.matcher(text).replaceAll("$1****");
    return REPLACE_OLD.matcher(out).replaceAll("$1****");
  }

  /** Whether the statement cut the text. */
  static boolean wasCut(@Nullable String text, int limit) {
    return text != null && text.length() > limit;
  }
}
