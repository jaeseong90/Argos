/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.RowReader;
import io.argos.server.integrations.spi.SqlSession;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The cost budget of one target (docs/21 section 3.3: "대상 DB CPU의 1% 미만이 목표"). The collectors of a
 * target run their statements through {@link #meter}, which adds each statement's elapsed time
 * (measured at the client, so network and transfer count too: an upper bound of the database time)
 * to a sliding window of {@link #WINDOW}. When the window holds more than {@link #FRACTION} of its
 * length, the items of the target stretch their intervals by the ratio (at most {@link
 * #MAX_STRETCH} times) until the cost falls back, and report the {@code collection_throttled}
 * warning for the runs they skip.
 */
public final class CostBudget {

  /** The window the cost is summed over. */
  public static final Duration WINDOW = Duration.ofMinutes(5);

  /** The share of the window the monitoring queries may take. */
  public static final double FRACTION = 0.01;

  /** The longest stretch of an interval. */
  public static final int MAX_STRETCH = 8;

  private static final int MAX_SAMPLES = 20_000;

  private final ArrayDeque<long[]> samples = new ArrayDeque<>();
  private final Map<String, Instant> lastRun = new HashMap<>();
  private final Map<String, Instant> lastInvoked = new HashMap<>();
  private long windowNanos;

  /** Adds the elapsed time of one statement that ended at {@code at}. */
  public synchronized void record(Instant at, long nanos) {
    if (nanos <= 0) {
      return;
    }
    samples.addLast(new long[] {at.toEpochMilli(), nanos});
    windowNanos += nanos;
    while (samples.size() > MAX_SAMPLES) {
      windowNanos -= samples.removeFirst()[1];
    }
  }

  /** The monitoring time spent in the window that ends now, in milliseconds. */
  public synchronized long usedMillis(Instant now) {
    expire(now);
    return windowNanos / 1_000_000L;
  }

  /** The budget of the window in milliseconds. */
  public static long budgetMillis() {
    return (long) (WINDOW.toMillis() * FRACTION);
  }

  /**
   * How many times its interval an item waits now: 1 within the budget, up to {@link #MAX_STRETCH}.
   */
  public synchronized int stretch(Instant now) {
    expire(now);
    long used = windowNanos / 1_000_000L;
    long budget = budgetMillis();
    if (used <= budget) {
      return 1;
    }
    long factor = (used + budget - 1) / budget;
    return (int) Math.min(MAX_STRETCH, factor);
  }

  /**
   * Whether an item may run now, called once per run the runner starts: always within the budget,
   * else when its stretched interval has passed since its last run. The interval is the gap between
   * the runner's calls (the operator's interval), half an interval of tolerance for the timer. A
   * run that goes ahead must be noted with {@link #ran}.
   */
  public synchronized boolean due(String item, Instant now) {
    Instant invoked = lastInvoked.put(item, now);
    int factor = stretch(now);
    Instant last = lastRun.get(item);
    if (factor <= 1 || last == null || invoked == null) {
      return true;
    }
    Duration interval = Duration.between(invoked, now);
    if (interval.isNegative() || interval.isZero()) {
      return true;
    }
    Instant next = last.plus(interval.multipliedBy(factor)).minus(interval.dividedBy(2));
    return !now.isBefore(next);
  }

  /** Notes that an item ran at {@code at}. */
  public synchronized void ran(String item, Instant at) {
    lastRun.put(item, at);
  }

  /** A session that adds the elapsed time of each statement to this budget. */
  public SqlSession meter(SqlSession session, Clock clock) {
    return new Metered(Objects.requireNonNull(session, "session"), clock, this);
  }

  private void expire(Instant now) {
    long limit = now.minus(WINDOW).toEpochMilli();
    while (!samples.isEmpty() && samples.peekFirst()[0] < limit) {
      windowNanos -= samples.removeFirst()[1];
    }
  }

  private static final class Metered implements SqlSession {
    private final SqlSession session;
    private final Clock clock;
    private final CostBudget budget;

    Metered(SqlSession session, Clock clock, CostBudget budget) {
      this.session = session;
      this.clock = clock;
      this.budget = budget;
    }

    @Override
    public DatabaseIdentity.Vendor vendor() {
      return session.vendor();
    }

    @Override
    public <T> List<T> query(FixedSql sql, int maxRows, RowReader<T> reader, Object... parameters)
        throws SQLException {
      long start = System.nanoTime();
      try {
        return session.query(sql, maxRows, reader, parameters);
      } finally {
        budget.record(clock.instant(), System.nanoTime() - start);
      }
    }

    @Override
    public String productVersion() throws SQLException {
      return session.productVersion();
    }
  }
}
