/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The log-based metrics of nginx access logs (ADR-0011 C-340, docs/23 section 6): per host and 10 s
 * of line time ({@code $time_local}),
 *
 * <ul>
 *   <li>{@value #REQUESTS} (counter, unit 1) by {@code status_class} ({@code 1xx} to {@code 5xx},
 *       {@code other}),
 *   <li>{@value #REQUEST_TIME} (gauge, ms) by {@code stat}: {@code avg}, {@code p95} (of at most
 *       {@value #MAX_SAMPLES} sampled requests a bucket) and {@code max}, from lines with {@code
 *       $request_time},
 *   <li>{@value #FIVE_XX_PERCENT} (gauge, percent): 5xx responses of all responses of the bucket,
 *       the metric of the {@code nginx_5xx_rate} template (templates have no ratios), written only
 *       for a bucket of at least {@value #MIN_REQUESTS_FOR_PERCENT} responses: a quiet host whose
 *       one request of ten seconds failed would otherwise read 100 % (the counter still counts it).
 * </ul>
 *
 * A bucket is written {@value #CLOSE_AFTER_MS} ms after it starts (the agent sends within a second
 * or two); lines of a closed bucket (a replay after an outage, a slow agent) open it again, so its
 * counter points add up and its gauges get a second value at the same time. Lines older than {@link
 * #MAX_AGE} are not counted (the metric store refuses them). Bounded memory: at most {@value
 * #MAX_BUCKETS} open buckets, lines beyond are not counted ({@link #overflow()}). Thread-safe.
 */
public final class NginxLogMetrics {

  /** The request counter. */
  public static final String REQUESTS = "nginx_http_requests";

  /** The request time gauges. */
  public static final String REQUEST_TIME = "nginx_request_time";

  /** The 5xx share gauge. */
  public static final String FIVE_XX_PERCENT = "nginx_http_5xx_percent";

  /** Bucket length. */
  static final long BUCKET_MS = 10_000;

  /** A bucket is written this long after it starts. */
  static final long CLOSE_AFTER_MS = 15_000;

  /** Open buckets at most. */
  static final int MAX_BUCKETS = 20_000;

  /** Responses a bucket needs before its 5xx share is written (about one a second). */
  static final int MIN_REQUESTS_FOR_PERCENT = 10;

  /** Sampled request times of a bucket for the p95. */
  static final int MAX_SAMPLES = 2_048;

  /** Lines older than this are not counted. */
  static final Duration MAX_AGE = Duration.ofHours(23);

  private static final List<String> CLASSES = List.of("1xx", "2xx", "3xx", "4xx", "5xx", "other");

  private record Key(long entityId, long startMs) {}

  /** The counts of one host's 10 s. */
  private static final class Bucket {
    final long[] classes = new long[CLASSES.size()];
    long total;
    long timed;
    double sumSeconds;
    double maxSeconds;
    final double[] samples = new double[MAX_SAMPLES];
    int sampled;
    final SplittableRandom random = new SplittableRandom();

    synchronized void add(int status, double seconds) {
      int c = status >= 100 && status < 600 ? status / 100 - 1 : CLASSES.size() - 1;
      classes[c]++;
      total++;
      if (!Double.isNaN(seconds) && seconds >= 0 && Double.isFinite(seconds)) {
        timed++;
        sumSeconds += seconds;
        maxSeconds = Math.max(maxSeconds, seconds);
        if (sampled < MAX_SAMPLES) {
          samples[sampled++] = seconds;
        } else {
          long slot = random.nextLong(timed);
          if (slot < MAX_SAMPLES) {
            samples[(int) slot] = seconds;
          }
        }
      }
    }
  }

  private final Map<Key, Bucket> buckets = new ConcurrentHashMap<>();
  private final AtomicLong overflow = new AtomicLong();

  /**
   * Counts one access log line.
   *
   * @param entityId the host entity
   * @param tsMs the line time
   * @param status the HTTP status
   * @param requestTimeSeconds {@code $request_time} in seconds, NaN without it
   * @param nowMs the intake's clock
   */
  public void record(long entityId, long tsMs, int status, double requestTimeSeconds, long nowMs) {
    if (tsMs < nowMs - MAX_AGE.toMillis() || tsMs > nowMs + 60_000) {
      return;
    }
    Key key = new Key(entityId, Math.floorDiv(tsMs, BUCKET_MS) * BUCKET_MS);
    Bucket bucket = buckets.get(key);
    if (bucket == null) {
      if (buckets.size() >= MAX_BUCKETS) {
        overflow.incrementAndGet();
        return;
      }
      bucket = buckets.computeIfAbsent(key, k -> new Bucket());
    }
    bucket.add(status, requestTimeSeconds);
  }

  /** Lines not counted because {@value #MAX_BUCKETS} buckets were open. */
  public long overflow() {
    return overflow.get();
  }

  /** Open buckets. */
  int open() {
    return buckets.size();
  }

  /** Removes the buckets closed at {@code nowMs} and returns their points. */
  public List<MetricPoint> drain(long nowMs) {
    return drain(nowMs, false);
  }

  /** Removes every bucket and returns its points (at stop). */
  public List<MetricPoint> drainAll() {
    return drain(Long.MAX_VALUE, true);
  }

  private List<MetricPoint> drain(long nowMs, boolean all) {
    List<MetricPoint> out = new ArrayList<>();
    Iterator<Map.Entry<Key, Bucket>> it = buckets.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<Key, Bucket> e = it.next();
      Key key = e.getKey();
      if (!all && key.startMs() + CLOSE_AFTER_MS > nowMs) {
        continue;
      }
      it.remove();
      points(key, e.getValue(), out);
    }
    return out;
  }

  private static void points(Key key, Bucket b, List<MetricPoint> out) {
    Instant ts = Instant.ofEpochMilli(key.startMs());
    synchronized (b) {
      for (int i = 0; i < CLASSES.size(); i++) {
        if (b.classes[i] > 0) {
          out.add(
              new MetricPoint(
                  key.entityId(),
                  REQUESTS,
                  Map.of("status_class", CLASSES.get(i)),
                  MetricKind.COUNTER,
                  "1",
                  ts,
                  b.classes[i]));
        }
      }
      if (b.total >= MIN_REQUESTS_FOR_PERCENT) {
        out.add(
            new MetricPoint(
                key.entityId(),
                FIVE_XX_PERCENT,
                Map.of(),
                MetricKind.GAUGE,
                "percent",
                ts,
                100.0 * b.classes[4] / b.total));
      }
      if (b.timed > 0) {
        double[] s = Arrays.copyOf(b.samples, b.sampled);
        Arrays.sort(s);
        double p95 = s[Math.max(0, (int) Math.ceil(0.95 * s.length) - 1)];
        out.add(time(key, ts, "avg", b.sumSeconds / b.timed));
        out.add(time(key, ts, "p95", p95));
        out.add(time(key, ts, "max", b.maxSeconds));
      }
    }
  }

  private static MetricPoint time(Key key, Instant ts, String stat, double seconds) {
    return new MetricPoint(
        key.entityId(),
        REQUEST_TIME,
        Map.of("stat", stat),
        MetricKind.GAUGE,
        "ms",
        ts,
        seconds * 1000.0);
  }
}
