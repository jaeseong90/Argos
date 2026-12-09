/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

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
import java.util.LinkedHashSet;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What the SQL Server items of one runner share: per target, the {@link SqlServerProbe} (read by
 * the first item's check after a connection or each hour, reused by the others for {@link
 * #PROBE_TTL}), the target's {@link CostBudget}, the counter baselines of the metrics item, the
 * plan rate limit, the time of the newest deadlock report read, the statements whose text the
 * server cannot give (encrypted modules), so they are not asked again on every poll, and the module
 * (stored procedure, function, trigger) each statement row belongs to.
 */
public final class SqlServerShared {

  /** How long a probe is reused (the checks of one cycle run within it). */
  public static final Duration PROBE_TTL = Duration.ofSeconds(5);

  private final TargetStates<SqlServerTargetState> states;
  private final Clock clock;

  /** Shared state on the system clock. */
  public SqlServerShared() {
    this(Clock.systemUTC());
  }

  /** Shared state on a clock (tests). */
  public SqlServerShared(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.states = new TargetStates<>(() -> new SqlServerTargetState(clock.instant()), 256);
  }

  /** The state of a target. */
  public SqlServerTargetState state(TargetInfo target) {
    return states.get(target.id(), clock.instant());
  }

  /** The probe of a target, read now when it is older than {@link #PROBE_TTL} or {@code fresh}. */
  public SqlServerProbe probe(SqlSession sql, TargetInfo target, boolean fresh)
      throws SQLException {
    SqlServerTargetState st = state(target);
    Instant now = clock.instant();
    SqlServerProbe p = st.probe;
    if (fresh || p == null || p.at().plus(PROBE_TTL).isBefore(now)) {
      p = SqlServerProbe.read(sql, now);
      SqlServerProbe old = st.probe;
      if (old != null && !old.version().equals(p.version())) {
        // Another server answers (an upgrade, a failover to another build): new baselines.
        st.resetBaselines();
      }
      st.probe = p;
    }
    return p;
  }

  /** The per-target state of the SQL Server items. */
  public static final class SqlServerTargetState {
    volatile @Nullable SqlServerProbe probe;
    final CostBudget budget = new CostBudget();
    volatile CounterDeltas counters = new CounterDeltas(4_000);
    final TokenBucket plans;
    final BoundedSet noText = new BoundedSet(4_096);
    final BoundedMap modules = new BoundedMap(8_192);
    volatile @Nullable Instant deadlocksAfter;
    volatile @Nullable Instant statementsPolledAt;

    SqlServerTargetState(Instant now) {
      this.plans = new TokenBucket(1.0, 5, now);
    }

    /** The cost budget of the target. */
    public CostBudget budget() {
      return budget;
    }

    synchronized void resetBaselines() {
      counters = new CounterDeltas(4_000);
      noText.clear();
      modules.clear();
    }
  }

  /** A map of at most {@code max} entries, the least recently written out first. */
  static final class BoundedMap {
    private final int max;
    private final LinkedHashMap<String, String> entries = new LinkedHashMap<>();

    BoundedMap(int max) {
      this.max = max;
    }

    synchronized @Nullable String get(String key) {
      return entries.get(key);
    }

    synchronized void put(String key, String value) {
      entries.remove(key);
      entries.put(key, value);
      while (entries.size() > max) {
        entries.remove(entries.keySet().iterator().next());
      }
    }

    synchronized int size() {
      return entries.size();
    }

    synchronized void clear() {
      entries.clear();
    }
  }

  /** A set of at most {@code max} keys, the oldest out first. */
  static final class BoundedSet {
    private final int max;
    private final LinkedHashSet<String> keys = new LinkedHashSet<>();

    BoundedSet(int max) {
      this.max = max;
    }

    synchronized boolean contains(String key) {
      return keys.contains(key);
    }

    synchronized void add(String key) {
      keys.remove(key);
      keys.add(key);
      while (keys.size() > max) {
        keys.remove(keys.iterator().next());
      }
    }

    synchronized void clear() {
      keys.clear();
    }
  }
}
