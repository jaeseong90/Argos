/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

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
import java.util.LinkedHashSet;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What the Oracle items of one runner share: per target, the {@link OracleProbe} (read by the first
 * item's check after a connection or each hour, reused by the others for {@link #PROBE_TTL}), the
 * target's {@link CostBudget}, the counter baselines of the metrics item, the plan rate limit, and
 * the statements whose text has aged out of the shared pool, so they are not asked again on every
 * poll.
 */
public final class OracleShared {

  /** How long a probe is reused (the checks of one cycle run within it). */
  public static final Duration PROBE_TTL = Duration.ofSeconds(5);

  private final TargetStates<OracleTargetState> states;
  private final Clock clock;

  /** Shared state on the system clock. */
  public OracleShared() {
    this(Clock.systemUTC());
  }

  /** Shared state on a clock (tests). */
  public OracleShared(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.states = new TargetStates<>(() -> new OracleTargetState(clock.instant()), 256);
  }

  /** The state of a target. */
  public OracleTargetState state(TargetInfo target) {
    return states.get(target.id(), clock.instant());
  }

  /** The probe of a target, read now when it is older than {@link #PROBE_TTL} or {@code fresh}. */
  public OracleProbe probe(SqlSession sql, TargetInfo target, boolean fresh) throws SQLException {
    OracleTargetState st = state(target);
    Instant now = clock.instant();
    OracleProbe p = st.probe;
    if (fresh || p == null || p.at().plus(PROBE_TTL).isBefore(now)) {
      p = OracleProbe.read(sql, now);
      OracleProbe old = st.probe;
      if (old != null && !old.version().equals(p.version())) {
        st.resetBaselines();
      }
      st.probe = p;
    }
    return p;
  }

  /** The per-target state of the Oracle items. */
  public static final class OracleTargetState {
    volatile @Nullable OracleProbe probe;
    final CostBudget budget = new CostBudget();
    volatile CounterDeltas counters = new CounterDeltas(2_000);
    final TokenBucket plans;
    final BoundedSet noText = new BoundedSet(4_096);
    volatile @Nullable Instant statementsPolledAt;

    OracleTargetState(Instant now) {
      this.plans = new TokenBucket(1.0, 5, now);
    }

    /** The cost budget of the target. */
    public CostBudget budget() {
      return budget;
    }

    synchronized void resetBaselines() {
      counters = new CounterDeltas(2_000);
      noText.clear();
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
