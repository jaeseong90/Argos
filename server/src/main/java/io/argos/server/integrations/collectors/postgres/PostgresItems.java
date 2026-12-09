/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.spi.CollectionItem;
import java.util.List;

/** The PostgreSQL Database Monitoring items, sharing one per-target state. */
public final class PostgresItems {
  private PostgresItems() {}

  /** The items with a new shared state. */
  public static List<CollectionItem> all() {
    return all(new PostgresShared());
  }

  /** The items over a given shared state (tests pass one with their clock). */
  public static List<CollectionItem> all(PostgresShared shared) {
    return List.of(
        new PostgresQueryMetricsItem(shared),
        new PostgresActivityItem(shared),
        new PostgresPlansItem(shared),
        new PostgresMetricsItem(shared),
        new PostgresSettingsItem(shared),
        new PostgresIndexesItem(shared));
  }
}
