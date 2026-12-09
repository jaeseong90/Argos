/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.CostBudget;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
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
 * The common frame of the PostgreSQL items (docs/21 sections 3.3 and 5.2): the check reads the
 * shared {@link PostgresProbe} and turns it into a {@link Capability}; a run first asks the
 * target's {@link CostBudget} whether it is due (a stretched interval while the monitoring queries
 * cost more than 1% of the database's time), meters its statements into the budget, and ends as a
 * warning instead of an error when a privilege or feature disappeared while it ran (the account was
 * revoked, the extension dropped): the target is never failed for a missing privilege.
 */
abstract class PostgresItem implements CollectionItem {

  /** Most texts kept in a fact. */
  static final int FACT_LIMIT = 200;

  final PostgresShared shared;

  PostgresItem(PostgresShared shared) {
    this.shared = Objects.requireNonNull(shared, "shared");
  }

  @Override
  public final Set<Vendor> vendors() {
    return Set.of(Vendor.POSTGRESQL);
  }

  @Override
  public final Capability check(SqlSession session, TargetInfo target) throws SQLException {
    return capability(shared.probe(session, target, false));
  }

  /** The capability of the item on a target with this probe. */
  abstract Capability capability(PostgresProbe probe);

  /** One run with the metered session. */
  abstract ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException;

  @Override
  public final ItemResult collect(CollectionContext context) throws SQLException {
    PostgresTargetState state = shared.state(context.target());
    Instant now = context.clock().instant();
    CostBudget budget = state.budget();
    if (!budget.due(id(), now)) {
      return throttled(budget, now, Map.of("skipped", "true"));
    }
    budget.ran(id(), now);
    SqlSession sql = budget.meter(context.sql(), context.clock());
    PostgresProbe probe = state.probe;
    if (probe == null) {
      probe = shared.probe(sql, context.target(), true);
    }
    Capability current = capability(probe);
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
      if (PostgresProbe.broken(e)) {
        throw e;
      }
      ItemResult degraded = lost(e, probe);
      if (degraded == null) {
        throw e;
      }
      // The privileges or features changed: read them again on the next run.
      state.probe = null;
      return degraded;
    }
    Instant end = context.clock().instant();
    if (result.status() == ItemStatus.OK && budget.stretch(end) > 1) {
      return throttled(budget, end, result.facts());
    }
    return result;
  }

  /**
   * The warning of a run that lost a privilege or feature while it ran, or null for other errors
   * (the runner classifies them).
   */
  @Nullable ItemResult lost(SQLException e, PostgresProbe probe) {
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    String detail = "SQLSTATE " + state;
    return switch (state) {
      case "42501" ->
          ItemResult.warning(
              Reasons.PRIVILEGE_MISSING, PostgresHints.privilege(probe), detail, Map.of());
      case "55000" ->
          ItemResult.warning(
              Reasons.PG_STAT_STATEMENTS_NOT_LOADED,
              PostgresHints.notLoaded(probe),
              detail,
              Map.of());
      case "42883", "42P01", "3F000" ->
          ItemResult.warning(
              Reasons.PG_STAT_STATEMENTS_MISSING, PostgresHints.missing(probe), detail, Map.of());
      case "55P03" ->
          ItemResult.warning(
              Reasons.QUERY_TIMEOUT, Reasons.hint(Reasons.QUERY_TIMEOUT), detail, Map.of());
      default -> null;
    };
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
