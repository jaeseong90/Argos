/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The indexes of a target at one time.
 *
 * @param at when they were read (server clock)
 * @param indexes the indexes read
 * @param truncated whether the list was cut at the row limit
 * @param missing the optimizer's missing index suggestions, the most valuable first (SQL Server;
 *     empty where the engine has none). The core keeps the first 200.
 */
public record IndexSnapshot(
    Instant at, List<IndexInfo> indexes, boolean truncated, List<MissingIndex> missing) {

  /** Checks and copies. */
  public IndexSnapshot {
    Objects.requireNonNull(at, "at");
    indexes = List.copyOf(indexes);
    missing = missing == null ? List.of() : List.copyOf(missing);
  }

  /** A snapshot without missing index suggestions. */
  public IndexSnapshot(Instant at, List<IndexInfo> indexes, boolean truncated) {
    this(at, indexes, truncated, List.of());
  }
}
