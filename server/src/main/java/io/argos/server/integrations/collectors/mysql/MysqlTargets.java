/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.collectors.CostBudget;
import io.argos.server.integrations.collectors.CounterDeltas;
import io.argos.server.integrations.collectors.TargetStates;
import io.argos.server.integrations.collectors.TokenBucket;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The per-target state the MySQL items share (one instance for all of them, made by {@link
 * MysqlItems#all}): the cached {@link MysqlProbe}, the target's {@link CostBudget}, the counter
 * baselines of {@code mysql_metrics}, the EXPLAIN rate limit (on average one per second, at most 5
 * at once, as the PostgreSQL items) and the statements whose EXPLAIN failed recently.
 */
public final class MysqlTargets {

  /** A check pass re-reads a probe older than this (one read serves all items of the pass). */
  static final Duration CHECK_FRESH = Duration.ofSeconds(50);

  /** A collection run re-reads a probe older than this (the runner checks every hour anyway). */
  static final Duration COLLECT_MAX_AGE = Duration.ofMinutes(65);

  /** How long a statement whose EXPLAIN failed is not tried again. */
  static final Duration EXPLAIN_RETRY = Duration.ofHours(1);

  private static final int MAX_EXPLAIN_FAILURES = 2_000;

  private final TargetStates<State> states;
  private final Clock clock;

  /** The states of up to 1,000 targets. */
  public MysqlTargets(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.states = new TargetStates<>(() -> new State(clock.instant()), 1_000);
  }

  /** The clock. */
  Clock clock() {
    return clock;
  }

  /** The state of a target. */
  State state(TargetInfo target) {
    return states.get(target.id(), clock.instant());
  }

  /** The probe for a check pass (read again unless a sibling item read it moments ago). */
  MysqlProbe probeForCheck(SqlSession sql, TargetInfo target) throws SQLException {
    State s = state(target);
    MysqlProbe p = s.probe;
    Instant now = clock.instant();
    if (p == null || p.at().plus(CHECK_FRESH).isBefore(now)) {
      p = s.update(MysqlProbe.read(sql, now));
    }
    return p;
  }

  /** The probe for a collection run (read when there is none, it is old, or {@code fresh}). */
  MysqlProbe probe(SqlSession sql, TargetInfo target, boolean fresh) throws SQLException {
    State s = state(target);
    MysqlProbe p = s.probe;
    Instant now = clock.instant();
    if (fresh || p == null || p.at().plus(COLLECT_MAX_AGE).isBefore(now)) {
      p = s.update(MysqlProbe.read(sql, now));
    }
    return p;
  }

  /** Drops what is kept of a target (tests; a removed target ages out by itself). */
  void forget(TargetInfo target) {
    states.remove(target.id());
  }

  /** The state of one target. */
  static final class State {
    volatile @Nullable MysqlProbe probe;
    final CostBudget budget = new CostBudget();
    volatile CounterDeltas counters = new CounterDeltas(4_000);

    /** The deadlocks Argos counts on MySQL 5.6 and 5.7 ({@code mysql_metrics}). */
    volatile MysqlMetricsItem.DeadlockCount deadlocks = new MysqlMetricsItem.DeadlockCount();

    final TokenBucket explains;
    private final Map<String, Instant> explainFailures =
        new LinkedHashMap<>(16, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
            return size() > MAX_EXPLAIN_FAILURES;
          }
        };

    /** When the server started (from {@code Uptime}), kept stable against rounding. */
    @Nullable Instant serverStart;

    /** When the statement statistics were last read (server clock of Argos). */
    @Nullable Instant lastStatsPoll;

    State(Instant now) {
      this.explains = new TokenBucket(1.0, 5, now);
    }

    /** Keeps a new probe; another server version (upgrade, failover) starts new baselines. */
    synchronized MysqlProbe update(MysqlProbe p) {
      MysqlProbe old = probe;
      if (old != null && !old.version().equals(p.version())) {
        counters = new CounterDeltas(4_000);
        deadlocks = new MysqlMetricsItem.DeadlockCount();
        serverStart = null;
        lastStatsPoll = null;
      }
      probe = p;
      return p;
    }

    /** Forgets the probe: the next run reads it again (a privilege or feature changed). */
    void stale() {
      probe = null;
    }

    /** Whether the EXPLAIN of a statement failed less than {@link #EXPLAIN_RETRY} ago. */
    synchronized boolean explainFailedRecently(String key, Instant now) {
      Instant at = explainFailures.get(key);
      return at != null && at.plus(EXPLAIN_RETRY).isAfter(now);
    }

    /** Notes a failed EXPLAIN. */
    synchronized void explainFailed(String key, Instant now) {
      explainFailures.put(key, now);
    }
  }
}
