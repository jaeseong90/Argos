/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import io.argos.server.storage.query.QueryRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Computes the status of every SLO from the minute and hour rollups (ADR-0010 C-285 (9), 12 §5.10).
 *
 * <p><b>Periodic, in one batch.</b> Every {@value #PERIOD_SECONDS} s ({@code argos-slo}) all SLOs
 * (at most 500) are evaluated with two ClickHouse statements whatever their number: {@code
 * slos/minutes} (the last 24 hours of {@code app_stat_1m} and {@code service_stat_1m}, summed per
 * burn-rate window and for the current hour) and {@code slos/hours} (the whole hours of the last 30
 * days of {@code app_stat_1h} and {@code service_stat_1h}, summed per SLO window). Both read only
 * the SLO applications (the {@code app_id} prefix of the sort keys) and, for service SLOs, only the
 * SLO services; the result is one row per application and per SLO service (at most 5,000). The
 * snapshot lives in memory (a few hundred bytes per SLO) and serves the list, the detail, the
 * dashboard line and the alert metrics {@code slo_burn_rate} and {@code slo_budget_remaining},
 * which the alert engine reads every 10 s without a query on its thread. Computing on request
 * instead would cost two statements per SLO and screen (the list shows 500) and would put queries
 * on the alert evaluation thread; the rollups change by the minute, so a minute-old value loses
 * nothing.
 *
 * <p>An SLO without a snapshot entry (just created or changed) is computed on demand ({@link
 * #statuses}) and kept. A failed refresh keeps the previous snapshot (its {@code evaluated_at}
 * shows the age; the alert source stops using values older than {@link #STALE_AFTER}); failures are
 * one WARN line per minute at most.
 */
public class SloEvaluator {

  /** Seconds between two refreshes. */
  public static final long PERIOD_SECONDS = 60;

  /** Values older than this are not used by the alert metrics (the evaluator is failing). */
  public static final Duration STALE_AFTER = Duration.ofMinutes(5);

  /** Query timeout in seconds (the endpoints' {@code x-argos-limits} timeout). */
  static final int TIMEOUT_SECONDS = 10;

  /** SLOs read for one refresh at most (the 500 limit, with room). */
  static final int MAX_SLOS = 1_000;

  private static final Logger LOG = LoggerFactory.getLogger(SloEvaluator.class);

  /** A placeholder that matches no application or service (empty arrays are never sent). */
  private static final long NONE = 0;

  private final SloRepository repository;
  private final QueryExecutor executor;
  private final Clock clock;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile Map<Long, SloStatus> snapshot = Map.of();
  private volatile long lastWarnNanos;
  private ThreadPoolTaskScheduler scheduler;

  public SloEvaluator(SloRepository repository, QueryExecutor executor, Clock clock) {
    this.repository = repository;
    this.executor = executor;
    this.clock = clock;
  }

  /** Starts the periodic refresh ({@code argos-slo}, the first 15 s after the start). */
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
    s.setPoolSize(1);
    s.setThreadNamePrefix("argos-slo-");
    s.setDaemon(true);
    s.setWaitForTasksToCompleteOnShutdown(false);
    s.initialize();
    // refreshAll() catches and logs every failure; the future carries nothing to check.
    var unused =
        s.scheduleAtFixedRate(
            this::refreshAll, clock.instant().plusSeconds(15), Duration.ofSeconds(PERIOD_SECONDS));
    scheduler = s;
  }

  /** Stops the periodic refresh. */
  public synchronized void stop() {
    if (scheduler != null) {
      scheduler.shutdown();
      scheduler = null;
    }
  }

  /** The last computed status of an SLO, or null. */
  public @Nullable SloStatus status(long sloId) {
    return snapshot.get(sloId);
  }

  /**
   * The statuses of {@code rows}: from the snapshot, the missing ones computed now (one batch) and
   * kept. A failed computation leaves them out.
   */
  public Map<Long, SloStatus> statuses(Collection<SloRow> rows) {
    Map<Long, SloStatus> current = snapshot;
    Map<Long, SloStatus> out = new HashMap<>();
    List<SloRow> missing = new ArrayList<>();
    for (SloRow r : rows) {
      SloStatus s = current.get(r.id());
      if (s != null && s.targetPercent().compareTo(r.targetPercent()) == 0) {
        out.put(r.id(), s);
      } else {
        missing.add(r);
      }
    }
    if (!missing.isEmpty()) {
      try {
        Map<Long, SloStatus> computed = evaluate(missing, clock.instant());
        out.putAll(computed);
        merge(computed);
      } catch (RuntimeException e) {
        warn("SLOs could not be evaluated on demand", e);
      }
    }
    return out;
  }

  /** Computes one SLO now and keeps it (after a create or a change). */
  public @Nullable SloStatus refresh(SloRow row) {
    try {
      Map<Long, SloStatus> computed = evaluate(List.of(row), clock.instant());
      merge(computed);
      return computed.get(row.id());
    } catch (RuntimeException e) {
      warn("An SLO could not be evaluated", e);
      forget(row.id());
      return null;
    }
  }

  /** Drops an SLO from the snapshot (deleted). */
  public void forget(long sloId) {
    synchronized (this) {
      Map<Long, SloStatus> next = new HashMap<>(snapshot);
      next.remove(sloId);
      snapshot = Map.copyOf(next);
    }
  }

  /**
   * One refresh of every SLO at the clock's now (the periodic tick, tests). Skipped while another
   * refresh runs.
   *
   * @return the SLOs evaluated, or -1 when skipped or failed
   */
  public int refreshAll() {
    if (!running.compareAndSet(false, true)) {
      return -1;
    }
    try {
      List<SloRow> rows = repository.list(null, MAX_SLOS);
      Map<Long, SloStatus> computed = evaluate(rows, clock.instant());
      synchronized (this) {
        snapshot = Map.copyOf(computed);
      }
      return computed.size();
    } catch (RuntimeException e) {
      warn("SLOs could not be evaluated", e);
      return -1;
    } finally {
      running.set(false);
    }
  }

  private synchronized void merge(Map<Long, SloStatus> computed) {
    if (computed.isEmpty()) {
      return;
    }
    Map<Long, SloStatus> next = new HashMap<>(snapshot);
    next.putAll(computed);
    snapshot = Map.copyOf(next);
  }

  /**
   * Computes the statuses of {@code rows} at {@code now} with the two batch statements.
   *
   * @throws RuntimeException when a statement fails
   */
  Map<Long, SloStatus> evaluate(Collection<SloRow> rows, Instant now) {
    if (rows.isEmpty()) {
      return Map.of();
    }
    Set<Long> apps = new TreeSet<>();
    Set<Long> serviceApps = new TreeSet<>();
    Set<Long> services = new TreeSet<>();
    for (SloRow r : rows) {
      if (r.serviceId() == null) {
        apps.add((long) r.appId());
      } else {
        serviceApps.add((long) r.appId());
        services.add(r.serviceId());
      }
    }
    Instant to = SloMath.windowEnd(now);
    Instant hourNow = SloMath.currentHour(now);
    QueryOptions options = QueryOptions.defaults().withTimeoutSeconds(TIMEOUT_SECONDS);

    QueryParams minuteParams =
        scope(QueryParams.create(), apps, serviceApps, services)
            .dateTime("from", to.minus(BurnWindow.H24.length()))
            .dateTime("to", to)
            .dateTime("hour_now", hourNow);
    for (BurnWindow w : BurnWindow.values()) {
      if (w != BurnWindow.H24) {
        minuteParams.dateTime("f_" + w.name().toLowerCase(Locale.ROOT), to.minus(w.length()));
      }
    }
    Map<Key, Minutes> minutes = new HashMap<>();
    for (QueryRow row : executor.query("slos/minutes", minuteParams, options)) {
      Minutes m = new Minutes();
      for (BurnWindow w : BurnWindow.values()) {
        m.windows.put(w, counts(row, w.name().toLowerCase(Locale.ROOT)));
      }
      m.currentHour = counts(row, "cur");
      minutes.put(key(row), m);
    }

    QueryParams hourParams =
        scope(QueryParams.create(), apps, serviceApps, services)
            .dateTime("from", hourNow.minus(Duration.ofDays(30)))
            .dateTime("to", hourNow)
            .dateTime("f_d7", hourNow.minus(Duration.ofDays(7)))
            .dateTime("f_d28", hourNow.minus(Duration.ofDays(28)));
    Map<Key, Map<Integer, SloCounts>> hours = new HashMap<>();
    QueryResult hourRows = executor.query("slos/hours", hourParams, options);
    for (QueryRow row : hourRows) {
      Map<Integer, SloCounts> byDays = new HashMap<>();
      byDays.put(7, counts(row, "d7"));
      byDays.put(28, counts(row, "d28"));
      byDays.put(30, counts(row, "d30"));
      hours.put(key(row), byDays);
    }

    Map<Long, SloStatus> out = new LinkedHashMap<>();
    for (SloRow r : rows) {
      Slo slo = Slo.of(r);
      Key k = new Key(r.appId(), r.serviceId() == null ? 0 : r.serviceId(), r.serviceId() != null);
      Minutes m = minutes.getOrDefault(k, Minutes.EMPTY);
      SloCounts window =
          hours
              .getOrDefault(k, Map.of())
              .getOrDefault(r.windowDays(), SloCounts.ZERO)
              .plus(m.currentHour);
      Map<BurnWindow, long[]> burn = new EnumMap<>(BurnWindow.class);
      for (BurnWindow w : BurnWindow.values()) {
        SloCounts c = m.windows.getOrDefault(w, SloCounts.ZERO);
        burn.put(w, new long[] {c.total(), slo.bad(c)});
      }
      out.put(
          r.id(),
          new SloStatus(
              r.id(),
              r.targetPercent(),
              window,
              slo.good(window),
              slo.bad(window),
              burn,
              SloMath.windowStart(now, r.windowDays()),
              to,
              now));
    }
    return out;
  }

  private static QueryParams scope(
      QueryParams p, Set<Long> apps, Set<Long> serviceApps, Set<Long> services) {
    return p.int64Array("apps", orNone(apps))
        .int64Array("service_apps", orNone(serviceApps))
        .uint64Array("services", orNone(services));
  }

  private static long[] orNone(Set<Long> values) {
    if (values.isEmpty()) {
      return new long[] {NONE};
    }
    return values.stream().mapToLong(Long::longValue).toArray();
  }

  private static Key key(QueryRow row) {
    return new Key((int) row.getLong("app_id"), row.getLong("svc"), row.getLong("is_service") == 1);
  }

  private static SloCounts counts(QueryRow row, String suffix) {
    return new SloCounts(
        value(row, "c_" + suffix),
        value(row, "e_" + suffix),
        value(row, "s_" + suffix),
        value(row, "t_" + suffix));
  }

  private static long value(QueryRow row, String column) {
    return row.isNull(column) ? 0 : row.getLong(column);
  }

  private void warn(String what, RuntimeException e) {
    long now = System.nanoTime();
    if (now - lastWarnNanos >= Duration.ofMinutes(1).toNanos()) {
      lastWarnNanos = now;
      LOG.warn("{}: {}", what, e.getClass().getSimpleName());
    } else {
      LOG.debug("{}: {}", what, e.toString());
    }
  }

  /** An application ({@code service} false, {@code serviceId} 0) or one of its services. */
  private record Key(int appId, long serviceId, boolean service) {}

  /** The minute rollup sums of one key. */
  private static final class Minutes {
    static final Minutes EMPTY = new Minutes();
    final Map<BurnWindow, SloCounts> windows = new EnumMap<>(BurnWindow.class);
    SloCounts currentHour = SloCounts.ZERO;
  }
}
