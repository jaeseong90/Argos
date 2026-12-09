/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The checks before decoding (docs/24 section 8.3, SEC-123): only the datagram length and its
 * source are looked at. Token buckets per source (20 per second, burst 200) and for all sources
 * (1,000 per second, burst 5,000); at most 10,000 sources are tracked, the least recently seen is
 * forgotten first (a forgotten source starts again with a full bucket, which is bounded by the
 * global bucket).
 */
public final class SourceGate {

  /** The verdict on one datagram. */
  public enum Verdict {
    /** Decode it. */
    PASS,
    /** Over a rate. */
    RATE_LIMITED,
    /** Longer than {@link TrapLimits#PACKET_MAX_BYTES}. */
    TOO_BIG
  }

  private final LongSupplier nanos;
  private final double perSource;
  private final int perSourceBurst;
  private final double globalRate;
  private final int globalBurst;
  private final Bucket global;
  private final Map<InetAddress, Bucket> sources;

  /** The limits of docs/24 section 8.3 on {@link System#nanoTime()}. */
  public SourceGate() {
    this(
        System::nanoTime,
        TrapLimits.PER_SOURCE_PER_SECOND,
        TrapLimits.PER_SOURCE_BURST,
        TrapLimits.GLOBAL_PER_SECOND,
        TrapLimits.GLOBAL_BURST,
        TrapLimits.SOURCES_TRACKED);
  }

  /** Other limits (tests). */
  public SourceGate(
      LongSupplier nanos,
      double perSource,
      int perSourceBurst,
      double global,
      int globalBurst,
      int maxSources) {
    this.nanos = nanos;
    this.perSource = perSource;
    this.perSourceBurst = perSourceBurst;
    this.global = new Bucket(globalBurst, nanos.getAsLong());
    this.sources = new SourceMap(maxSources);
    this.globalRate = global;
    this.globalBurst = globalBurst;
  }

  /** The verdict on a datagram of {@code length} bytes from {@code source}. */
  public synchronized Verdict admit(InetAddress source, int length) {
    if (length > TrapLimits.PACKET_MAX_BYTES) {
      return Verdict.TOO_BIG;
    }
    long now = nanos.getAsLong();
    Bucket b = sources.get(source);
    if (b == null) {
      b = new Bucket(perSourceBurst, now);
      sources.put(source, b);
    }
    b.refill(now, perSource, perSourceBurst);
    global.refill(now, globalRate, globalBurst);
    if (b.tokens < 1 || global.tokens < 1) {
      return Verdict.RATE_LIMITED;
    }
    b.tokens -= 1;
    global.tokens -= 1;
    return Verdict.PASS;
  }

  /** Sources tracked now. */
  public synchronized int trackedSources() {
    return sources.size();
  }

  private static final class Bucket {
    double tokens;
    long at;

    Bucket(int burst, long now) {
      this.tokens = burst;
      this.at = now;
    }

    void refill(long now, double perSecond, int burst) {
      if (now > at) {
        tokens = Math.min(burst, tokens + (now - at) / 1e9 * perSecond);
        at = now;
      }
    }
  }

  private static final class SourceMap extends LinkedHashMap<InetAddress, Bucket> {
    private static final long serialVersionUID = 1L;
    private final int max;

    SourceMap(int max) {
      super(256, 0.75f, true);
      this.max = max;
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<InetAddress, Bucket> eldest) {
      return size() > max;
    }
  }
}
