/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.items;

import io.argos.server.integrations.collectors.mysql.MysqlItems;
import io.argos.server.integrations.collectors.oracle.OracleItems;
import io.argos.server.integrations.collectors.postgres.PostgresItems;
import io.argos.server.integrations.collectors.sqlserver.SqlServerItems;
import io.argos.server.integrations.spi.CollectionItem;
import java.util.ArrayList;
import java.util.List;

/**
 * The built-in collection items (stage 1: {@link ConnectionItem} for all four vendors). Stage 2
 * adds the Database Monitoring collectors here; a standalone collector uses the same list.
 */
public final class ItemCatalog {
  private ItemCatalog() {}

  /** Every built-in item, the connection item first. */
  public static List<CollectionItem> builtIn() {
    List<CollectionItem> items = new ArrayList<>();
    items.add(new ConnectionItem());
    items.addAll(PostgresItems.all());
    items.addAll(MysqlItems.all());
    items.addAll(SqlServerItems.all());
    items.addAll(OracleItems.all());
    return List.copyOf(items);
  }
}
