/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.spi.CollectionItem;
import java.util.List;

/** The Oracle collection items (docs/21, C-306), on one shared per-target state. */
public final class OracleItems {
  private OracleItems() {}

  /** New items of one runner (they share the probe, the cost budget and the baselines). */
  public static List<CollectionItem> all() {
    return all(new OracleShared());
  }

  /** New items on {@code shared} (tests: a clock). */
  public static List<CollectionItem> all(OracleShared shared) {
    return List.of(
        new OracleQueryMetricsItem(shared),
        new OracleActivityItem(shared),
        new OraclePlansItem(shared),
        new OracleMetricsItem(shared),
        new OracleSettingsItem(shared),
        new OracleIndexesItem(shared));
  }
}
