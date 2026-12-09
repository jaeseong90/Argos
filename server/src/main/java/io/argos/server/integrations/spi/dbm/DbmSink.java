/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import io.argos.server.integrations.spi.TargetInfo;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Where an engine collector puts Database Monitoring data (docs/21 sections 2 and 3, C-306).
 * Implemented by the DBM core; thread-safe; never blocks the collector on storage (buffered) and
 * never throws for invalid input: it drops and counts it. Texts handed over are raw as the database
 * returned them; the core masks them before anything is kept (docs/21 section 6).
 */
public interface DbmSink {

  /** A sink that keeps nothing (the core is not wired, or the target is being removed). */
  DbmSink NOOP =
      new DbmSink() {
        @Override
        public void queryStats(TargetInfo target, QueryStatPoll poll) {}

        @Override
        public boolean needsText(TargetInfo target, String sourceId) {
          return false;
        }

        @Override
        public void activity(TargetInfo target, ActivitySnapshot snapshot) {}

        @Override
        public boolean wantsPlan(TargetInfo target, String statementText) {
          return false;
        }

        @Override
        public void plan(TargetInfo target, PlanSample plan) {}

        @Override
        public void settings(TargetInfo target, SettingsSnapshot settings) {}

        @Override
        public void indexes(TargetInfo target, IndexSnapshot indexes) {}
      };

  /**
   * One poll of the cumulative statement statistics of a target. The core computes the increase
   * against the previous poll of the same target and row (docs/21 section 3.2); the first poll
   * after a server start only sets the baseline.
   */
  void queryStats(TargetInfo target, QueryStatPoll poll);

  /**
   * Whether the core lacks the text of a statement row: a collector that reads statistics without
   * texts (PostgreSQL {@code pg_stat_statements(false)}) asks this and reads texts only for these.
   */
  boolean needsText(TargetInfo target, String sourceId);

  /**
   * One snapshot of the sessions of a target. The core masks and signs the texts, keeps the samples
   * and derives the {@code db_*} metrics (docs/21 section 3.4).
   */
  void activity(TargetInfo target, ActivitySnapshot snapshot);

  /**
   * Whether the core wants a plan of this statement now (per-statement and per-plan hourly caps,
   * docs/21 section 2): a collector asks before it runs EXPLAIN or reads a cached plan.
   *
   * @param statementText the statement as the collector would explain it (raw)
   */
  boolean wantsPlan(TargetInfo target, String statementText);

  /** One execution plan of a statement. */
  void plan(TargetInfo target, PlanSample plan);

  /** The server settings (compared with the previous snapshot for the change history). */
  void settings(TargetInfo target, SettingsSnapshot settings);

  /** The index list (for the missing and unused index recommendations). */
  void indexes(TargetInfo target, IndexSnapshot indexes);

  /**
   * Deadlock reports read since the last run (SQL Server; other engines report a deadlock count
   * metric instead). The core de-duplicates by {@link DeadlockReport#id()}. Added by PM for the SQL
   * Server lane; the default keeps nothing until the core implements it.
   */
  default void deadlocks(TargetInfo target, List<DeadlockReport> reports) {}

  /**
   * Drops every piece of in-memory state the core keeps for a target (delta baselines, caps,
   * caches): called by the runner when the target is deleted or disabled. Stored data stays until
   * its retention ends.
   */
  default void forget(UUID targetId) {}

  /**
   * The replication role a target's metrics item read in this cycle (ADR-0011 C-323): the raw
   * {@code db_role} fact (primary, standby, replica, secondary, writer, reader, mixed, resolving,
   * physical_standby, ...). Called by the runner, never by an item; the core keeps the last role,
   * records a change as an event and writes {@code db_role_changes}.
   *
   * @param clusterEntityId the cluster entity the instance is a member of, or null
   */
  default void role(TargetInfo target, String role, @Nullable Long clusterEntityId, Instant at) {}
}
