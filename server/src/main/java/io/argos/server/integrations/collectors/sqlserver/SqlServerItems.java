/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.spi.CollectionItem;
import java.util.List;

/** The SQL Server collection items (docs/21, C-306), on one shared per-target state. */
public final class SqlServerItems {
  private SqlServerItems() {}

  /** New items of one runner (they share the probe, the cost budget and the baselines). */
  public static List<CollectionItem> all() {
    return all(new SqlServerShared());
  }

  /** New items on {@code shared} (tests: a clock). */
  public static List<CollectionItem> all(SqlServerShared shared) {
    return List.of(
        new SqlServerQueryMetricsItem(shared),
        new SqlServerActivityItem(shared),
        new SqlServerPlansItem(shared),
        new SqlServerDeadlocksItem(shared),
        new SqlServerMetricsItem(shared),
        new SqlServerSettingsItem(shared),
        new SqlServerIndexesItem(shared));
  }
}
