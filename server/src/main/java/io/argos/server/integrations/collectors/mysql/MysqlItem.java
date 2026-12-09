/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.CostBudget;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The common frame of the MySQL items (docs/21 sections 3.3 and 5.2), as the PostgreSQL items: the
 * check reads the shared {@link MysqlProbe} and turns it into a {@link Capability}; a run first
 * asks the target's {@link CostBudget} whether it is due (a stretched interval while the monitoring
 * queries cost more than 1% of the database's time), meters its statements into the budget, and
 * ends as a warning instead of an error when a privilege or feature disappeared while it ran (a
 * revoked grant, a disabled consumer): the target is never failed for a missing privilege.
 *
 * <p>No message of the database reaches a result: a MySQL error text can quote the statement (with
 * its literals); details name the error code only.
 */
abstract class MysqlItem implements CollectionItem {

  final MysqlTargets targets;

  MysqlItem(MysqlTargets targets) {
    this.targets = Objects.requireNonNull(targets, "targets");
  }

  @Override
  public final Set<Vendor> vendors() {
    return Set.of(Vendor.MYSQL);
  }

  @Override
  public final Capability check(SqlSession session, TargetInfo target) throws SQLException {
    return capability(targets.probeForCheck(session, target));
  }

  /** The capability of the item on a target with this probe. */
  abstract Capability capability(MysqlProbe probe);

  /** One run with the metered session. */
  abstract ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException;

  @Override
  public final ItemResult collect(CollectionContext context) throws SQLException {
    MysqlTargets.State state = targets.state(context.target());
    Instant now = context.clock().instant();
    CostBudget budget = state.budget;
    if (!budget.due(id(), now)) {
      return throttled(budget, now, Map.of("skipped", "true"));
    }
    budget.ran(id(), now);
    SqlSession sql = budget.meter(context.sql(), context.clock());
    MysqlProbe probe = targets.probe(sql, context.target(), false);
    Capability current = capability(probe);
    if (current.state() == Capability.State.UNAVAILABLE
        && probe.at().plus(MysqlTargets.CHECK_FRESH).isBefore(now)) {
      // Fixed since (a grant, a consumer turned on)? Read again at most once a check period.
      probe = targets.probe(sql, context.target(), true);
      current = capability(probe);
    }
    if (current.state() == Capability.State.UNAVAILABLE) {
      // The last check found the item usable but a later probe did not (the hourly check updates
      // the runner): report it without running.
      return ItemResult.warning(
          Objects.requireNonNullElse(current.reason(), Reasons.PRIVILEGE_MISSING),
          Objects.requireNonNullElse(current.hint(), Reasons.hint(Reasons.PRIVILEGE_MISSING)),
          null,
          Map.of("capability", current.state().key()));
    }
    ItemResult result;
    try {
      result = run(context, sql, probe, state);
    } catch (SQLException e) {
      MysqlProbe.rethrowBroken(e);
      ItemResult degraded = lost(e, probe);
      if (degraded == null) {
        throw e;
      }
      // The privileges or features changed: read them again on the next run.
      state.stale();
      return degraded;
    }
    Instant end = context.clock().instant();
    if (result.status() == ItemStatus.OK && budget.stretch(end) > 1) {
      return throttled(budget, end, result.facts());
    }
    return result;
  }

  /**
   * The warning of a run that lost a privilege or feature while it ran or hit a server-side limit,
   * or null for other errors (the runner classifies them).
   */
  static @Nullable ItemResult lost(SQLException e, MysqlProbe probe) {
    String detail = detail(e);
    return switch (e.getErrorCode()) {
      // table, column, privilege, database, routine access denied
      case 1142, 1143, 1227, 1044, 1370 ->
          ItemResult.warning(
              Reasons.PRIVILEGE_MISSING,
              Reasons.hint(Reasons.PRIVILEGE_MISSING)
                  + " Account: "
                  + MysqlHints.account(probe)
                  + ".",
              detail,
              Map.of());
      // unknown table or column: the Performance Schema was turned off or its tables differ
      case 1146, 1054, 1109 ->
          ItemResult.warning(
              Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF,
              MysqlHints.performanceSchemaOff(probe),
              detail,
              Map.of());
      // the procedure was dropped
      case 1305 ->
          ItemResult.warning(
              Reasons.MYSQL_EXPLAIN_PROCEDURE_MISSING,
              MysqlHints.explainMissing(probe),
              detail,
              Map.of());
      // max_execution_time, lock wait timeouts, query interrupted by the JDBC timeout
      case 3024, 1205, 1317 ->
          ItemResult.warning(
              Reasons.QUERY_TIMEOUT, Reasons.hint(Reasons.QUERY_TIMEOUT), detail, Map.of());
      default -> null;
    };
  }

  /** The detail of a database error without its message (it may quote a statement). */
  static String detail(SQLException e) {
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    return "MySQL error " + e.getErrorCode() + " (SQLSTATE " + state + ")";
  }

  private static ItemResult throttled(CostBudget budget, Instant now, Map<String, String> facts) {
    Map<String, String> f = new LinkedHashMap<>(facts);
    f.put("cost_ms_5m", Long.toString(budget.usedMillis(now)));
    f.put("cost_budget_ms_5m", Long.toString(CostBudget.budgetMillis()));
    f.put("interval_stretch", Integer.toString(budget.stretch(now)));
    return ItemResult.warning(
        Reasons.COLLECTION_THROTTLED, Reasons.hint(Reasons.COLLECTION_THROTTLED), null, f);
  }
}
