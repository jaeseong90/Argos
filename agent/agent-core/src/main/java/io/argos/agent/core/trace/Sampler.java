/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.trace;

import io.argos.agent.core.config.AgentConfig;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The profile decision at the end of a transaction (10 §9.2 step 3, DSN-10-08): an error
 * transaction sends its profile; a transaction at least as slow as the slow threshold of its
 * service ({@code sampling.profile.slow-threshold-ms}: per-service value, else the default 1,000
 * ms) sends it; any other one sends it with probability {@code sampling.profile.normal-rate} (1.0
 * since ADR-0011 C-330, {@link ThreadLocalRandom}) while fewer than {@code
 * sampling.profile.normal-max-per-second} (50) normal transactions were chosen in the current
 * wall-clock second; further normal ones of that second are not profiled. Errors, slow transactions
 * and the reasons the tracer forces ({@link #JDBC_ISSUE}) never count against that cap and are
 * never held back by it.
 *
 * <p>The cap is one {@link AtomicLong} (the second and the count of that second packed into one
 * value): a lock-free compare-and-set on the end of a transaction, a plain read once the cap of the
 * second is reached, no allocation. Thresholds and rates are immutable; a configuration change
 * replaces the whole sampler (and starts a new count), while {@link #withMaxNormalRate} keeps the
 * count of the sampler it derives from.
 */
public final class Sampler {
  /** Not captured. */
  public static final int NONE = 0;

  /**
   * Not captured because the per-second cap held a normal transaction back: returned only by {@link
   * #decideAtEnd}, never stored ({@link #decide} answers {@link #NONE}). ADR-0011 C-330 (6): the
   * end path counts it in {@code argos_agent_profiles_capped_total}.
   */
  public static final int NONE_CAPPED = -1;

  /** Captured: the transaction is an error. */
  public static final int ERROR = 1;

  /** Captured: the transaction reached the slow threshold of its service. */
  public static final int SLOW = 2;

  /** Captured: chosen at random ({@code normal-rate}). */
  public static final int RANDOM = 3;

  /**
   * Captured: the transaction had a JDBC resource issue (10 §20.1, C-310: like an error, at most
   * {@code jdbc.leak.profile-per-minute} per minute). Decided by the tracer, not by {@link
   * #decide}.
   */
  public static final int JDBC_ISSUE = 4;

  /** Default slow threshold (10 §15). */
  public static final int DEFAULT_SLOW_THRESHOLD_MS = 1000;

  /** Default normal rate (10 §15, ADR-0011 C-330 (1)). */
  public static final double DEFAULT_NORMAL_RATE = 1.0;

  /** Default of {@code sampling.profile.normal-max-per-second} (10 §15, ADR-0011 C-330 (2)). */
  public static final int DEFAULT_NORMAL_MAX_PER_SECOND = 50;

  /** Bits of the per-second count in {@link #capState}; the second takes the rest. */
  private static final int COUNT_BITS = 24;

  private static final long COUNT_MASK = (1L << COUNT_BITS) - 1L;

  /** Per-service thresholds kept at most (the configuration's own cap). */
  static final int MAX_SERVICES = 1_000;

  /** Uniform random numbers in [0, 1). */
  public interface RandomSource {
    double nextDouble();
  }

  private static final RandomSource THREAD_LOCAL_RANDOM = new ThreadLocalSource();

  private final long defaultSlowNanos;
  private final Map<String, Long> serviceSlowNanos;
  private final double normalRate;
  private final RandomSource random;
  // 0: no cap. Otherwise the normal profiles allowed per wall-clock second (ADR-0011 C-330 (2)).
  private final int normalMaxPerSecond;
  // (wall-clock second << COUNT_BITS) | normal profiles chosen in that second; shared with the
  // samplers withMaxNormalRate derives from this one.
  private final AtomicLong capState;

  /** A sampler with {@link ThreadLocalRandom} as random source and no per-second cap. */
  public Sampler(int defaultSlowMs, Map<String, Integer> services, double normalRate) {
    this(defaultSlowMs, services, normalRate, 0, THREAD_LOCAL_RANDOM);
  }

  /** A sampler with {@code random} as random source and no per-second cap (tests). */
  public Sampler(
      int defaultSlowMs, Map<String, Integer> services, double normalRate, RandomSource random) {
    this(defaultSlowMs, services, normalRate, 0, random);
  }

  /**
   * A sampler with {@code random} as random source (null: {@link ThreadLocalRandom}) and at most
   * {@code normalMaxPerSecond} normal profiles per wall-clock second (0 or less: no cap).
   */
  public Sampler(
      int defaultSlowMs,
      Map<String, Integer> services,
      double normalRate,
      int normalMaxPerSecond,
      RandomSource random) {
    this.defaultSlowNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, defaultSlowMs));
    Map<String, Long> copy = new HashMap<String, Long>();
    if (services != null) {
      for (Map.Entry<String, Integer> entry : services.entrySet()) {
        if (copy.size() >= MAX_SERVICES) {
          break;
        }
        if (entry.getKey() != null && entry.getValue() != null) {
          copy.put(
              entry.getKey(),
              TimeUnit.MILLISECONDS.toNanos(Math.max(0, entry.getValue().intValue())));
        }
      }
    }
    this.serviceSlowNanos = Collections.unmodifiableMap(copy);
    this.normalRate = Double.isNaN(normalRate) ? 0.0 : Math.max(0.0, Math.min(1.0, normalRate));
    this.random = random == null ? THREAD_LOCAL_RANDOM : random;
    this.normalMaxPerSecond = Math.max(0, normalMaxPerSecond);
    this.capState = new AtomicLong(-1L);
  }

  /**
   * The 10 §15 defaults: 1,000 ms for every service, normal rate 1.0, at most 50 normal profiles
   * per second.
   */
  public static Sampler defaults() {
    return new Sampler(
        DEFAULT_SLOW_THRESHOLD_MS,
        Collections.<String, Integer>emptyMap(),
        DEFAULT_NORMAL_RATE,
        DEFAULT_NORMAL_MAX_PER_SECOND,
        null);
  }

  /**
   * {@code sampling.profile.slow-threshold-ms} (default and per service), {@code normal-rate} and
   * {@code normal-max-per-second}.
   */
  public static Sampler of(AgentConfig config) {
    return new Sampler(
        config.slowThresholdMs(),
        config.slowThresholdServices(),
        config.normalRate(),
        config.normalMaxPerSecond(),
        null);
  }

  /**
   * {@link #decide(boolean, long, String, long)} at the current wall-clock time ({@link
   * System#currentTimeMillis()}).
   */
  public int decide(boolean error, long elapsedNanos, String service) {
    return decide(error, elapsedNanos, service, System.currentTimeMillis());
  }

  /**
   * {@link #ERROR}, {@link #SLOW}, {@link #RANDOM} (profile captured) or {@link #NONE}, in this
   * order of precedence. {@code elapsedNanos} is the monotonic elapsed time (D-01); {@code nowMs}
   * the wall-clock time of the end, whose second the per-second cap counts in. A normal transaction
   * the rate chose is {@link #NONE} once {@code normal-max-per-second} were chosen in that second.
   */
  public int decide(boolean error, long elapsedNanos, String service, long nowMs) {
    int reason = decideAtEnd(error, elapsedNanos, service, nowMs);
    return reason == NONE_CAPPED ? NONE : reason;
  }

  /**
   * {@link #decide(boolean, long, String, long)}, except that a normal transaction the rate chose
   * but the per-second cap held back is {@link #NONE_CAPPED} instead of {@link #NONE} (the
   * transaction's end path, which counts it).
   */
  public int decideAtEnd(boolean error, long elapsedNanos, String service, long nowMs) {
    if (error) {
      return ERROR;
    }
    if (elapsedNanos >= slowThresholdNanos(service)) {
      return SLOW;
    }
    if (normalRate > 0.0 && random.nextDouble() < normalRate) {
      return normalMaxPerSecond == 0 || acquireNormal(nowMs) ? RANDOM : NONE_CAPPED;
    }
    return NONE;
  }

  /**
   * Counts one normal profile in the wall-clock second of {@code nowMs}; false when that second
   * already has {@code normal-max-per-second}. Lock-free: a compare-and-set (retried only when
   * another thread counted meanwhile), a plain read once the cap is reached; a new second (also a
   * clock step back) starts the count anew.
   */
  private boolean acquireNormal(long nowMs) {
    long second = Math.floorDiv(nowMs, 1000L) & (-1L >>> COUNT_BITS);
    while (true) {
      long state = capState.get();
      long next;
      if (state >>> COUNT_BITS != second || state == -1L) {
        next = (second << COUNT_BITS) | 1L;
      } else {
        long count = state & COUNT_MASK;
        if (count >= normalMaxPerSecond) {
          return false;
        }
        next = state + 1L;
      }
      if (capState.compareAndSet(state, next)) {
        return true;
      }
    }
  }

  /** {@code sampling.profile.normal-max-per-second} of this sampler; 0 = no cap. */
  public int normalMaxPerSecond() {
    return normalMaxPerSecond;
  }

  /** The slow threshold of {@code service} in nanoseconds. */
  public long slowThresholdNanos(String service) {
    if (service != null && !serviceSlowNanos.isEmpty()) {
      Long own = serviceSlowNanos.get(service);
      if (own != null) {
        return own.longValue();
      }
    }
    return defaultSlowNanos;
  }

  public double normalRate() {
    return normalRate;
  }

  /**
   * This sampler with the normal rate lowered to {@code maxRate} (the server's {@code
   * Throttle.profile_normal_rate}, 11 §6, A-3): the rate never rises above this sampler's own rate,
   * thresholds stay. Returns this sampler when {@code maxRate} does not lower the rate.
   */
  public Sampler withMaxNormalRate(double maxRate) {
    if (Double.isNaN(maxRate) || maxRate >= normalRate) {
      return this;
    }
    return new Sampler(this, Math.max(0.0, maxRate));
  }

  private Sampler(Sampler base, double normalRate) {
    this.defaultSlowNanos = base.defaultSlowNanos;
    this.serviceSlowNanos = base.serviceSlowNanos;
    this.normalRate = normalRate;
    this.random = base.random;
    // A cap of the rate (throttle, overhead) keeps the count of the second.
    this.normalMaxPerSecond = base.normalMaxPerSecond;
    this.capState = base.capState;
  }

  private static final class ThreadLocalSource implements RandomSource {
    @Override
    public double nextDouble() {
      return ThreadLocalRandom.current().nextDouble();
    }
  }
}
