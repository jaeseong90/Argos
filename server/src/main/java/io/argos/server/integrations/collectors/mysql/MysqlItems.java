/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.spi.CollectionItem;
import java.time.Clock;
import java.util.List;

/** The MySQL collection items (docs/21, C-306), on one shared per-target state. */
public final class MysqlItems {
  private MysqlItems() {}

  /** New items of one runner (they share the probe, the cost budget and the baselines). */
  public static List<CollectionItem> all() {
    return all(Clock.systemUTC());
  }

  /** New items on a clock (tests). */
  public static List<CollectionItem> all(Clock clock) {
    return all(new MysqlTargets(clock));
  }

  /** New items on {@code targets} (tests: the shared state). */
  public static List<CollectionItem> all(MysqlTargets targets) {
    return List.of(
        new MysqlQueryMetricsItem(targets),
        new MysqlActivityItem(targets),
        new MysqlPlansItem(targets),
        new MysqlMetricsItem(targets),
        new MysqlSettingsItem(targets),
        new MysqlIndexesItem(targets));
  }
}
