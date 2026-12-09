/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.CostBudget;
import io.argos.server.integrations.collectors.sqlserver.SqlServerShared.SqlServerTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What every SQL Server item does the same way: the probe and its capabilities, the target's cost
 * budget (docs/21 section 3.3) and the metered session.
 */
abstract class SqlServerItem implements CollectionItem {

  /** The shared per-target state. */
  final SqlServerShared shared;

  SqlServerItem(SqlServerShared shared) {
    this.shared = Objects.requireNonNull(shared, "shared");
  }

  @Override
  public final Set<Vendor> vendors() {
    return Set.of(Vendor.SQLSERVER);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  public final Capability check(SqlSession session, TargetInfo target) throws SQLException {
    return capability(shared.probe(session, target, false));
  }

  /** The capability of this item on a target with this probe. */
  abstract Capability capability(SqlServerProbe probe);

  /** The probe of the last check (read now when there is none yet). */
  final SqlServerProbe probe(CollectionContext context) throws SQLException {
    SqlServerTargetState st = shared.state(context.target());
    SqlServerProbe p = st.probe;
    return p != null ? p : shared.probe(context.sql(), context.target(), true);
  }

  /**
   * The cost budget's verdict for this run: null to run (the run is noted), or the {@code
   * collection_throttled} warning when the target's monitoring queries used more than their share
   * of the window and this item's stretched interval has not passed yet.
   */
  final @Nullable ItemResult throttled(CollectionContext context) {
    SqlServerTargetState st = shared.state(context.target());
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

  /** The unavailable capability for a login without the server state permission. */
  static Capability noServerState(SqlServerProbe probe) {
    return Capability.unavailable(
        Reasons.SQLSERVER_SERVER_STATE_MISSING,
        Reasons.hint(Reasons.SQLSERVER_SERVER_STATE_MISSING) + " " + probe.serverStateGrant());
  }

  /** Whether the time left of the run is below a quarter of its budget. */
  static boolean runningOut(CollectionContext context) {
    return context.remaining().compareTo(context.budget().dividedBy(4)) < 0;
  }
}
