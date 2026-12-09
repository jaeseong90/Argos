/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.metricstore.api.MetricSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * One run of a collection item on one target (ADR-0011 C-295 (4)): what the runner gives the item.
 * Points the item writes go to the generic metric store; their entity is {@link
 * TargetInfo#entityId()} (the runner has registered it). The item stops when {@link #remaining()}
 * is zero: statements of the {@link SqlSession} never run past the deadline.
 */
public interface CollectionContext {

  /** The target. */
  TargetInfo target();

  /** The target's SQL session. */
  SqlSession sql();

  /**
   * The metric store (a no-op sink while the store is not available: the result says how many
   * points were kept).
   */
  MetricSink metrics();

  /**
   * The Database Monitoring sink (docs/21, C-306): statement statistics, session snapshots, plans,
   * settings and indexes. {@link DbmSink#NOOP} until the DBM core is wired.
   */
  default DbmSink dbm() {
    return DbmSink.NOOP;
  }

  /** The server clock. */
  Clock clock();

  /** The whole budget of this run. */
  Duration budget();

  /** When the budget ends. */
  Instant deadline();

  /** Time left of the budget (zero when it is spent). */
  default Duration remaining() {
    Duration left = Duration.between(clock().instant(), deadline());
    return left.isNegative() ? Duration.ZERO : left;
  }
}
