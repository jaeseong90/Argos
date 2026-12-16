/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The window of the {@code GetMetricData} polls of one CloudWatch collector and which of the points
 * it returns are written (ADR-0011 C-347, docs/27 section 3.1 item 8), shared by the RDS poller
 * ({@link CloudWatchPoller}) and the AWS account runner. Not thread-safe: one poll at a time.
 *
 * <ul>
 *   <li>Every completed point after the series' last written time is written, once: the store keeps
 *       every point it is given, so a point is never written twice and never one older than the
 *       newest written one of its series.
 *   <li>A point is complete when the end of its period plus the settle time is not after now
 *       ({@link #complete}). A {@code Sum} of a period that is still filling (the newest point of a
 *       window that ends inside it) would read as a drop; it is held and written by a later poll.
 *   <li>The window reaches back the interval, the settle time and {@link #LATE} from the current
 *       minute, and after a failed poll back to the end of the last poll that went through; the
 *       first poll after a restart reaches back to the oldest of the newest stored points (the
 *       series floors), never more than {@link #MAX_BACKFILL}. The start is aligned to {@link
 *       #ALIGN}, so that the periods (60 or 300 seconds) of successive windows have the same
 *       boundaries and a period is never counted in two buckets.
 * </ul>
 */
public final class CloudWatchWindow {

  /** How far back every window reaches beyond the interval and the settle time: late points. */
  public static final Duration LATE = Duration.ofMinutes(10);

  /** The longest gap a first poll after a restart, or after failed polls, fills. */
  public static final Duration MAX_BACKFILL = Duration.ofHours(3);

  /** The settle time of the account runner unless the account sets one (1 to 15 minutes). */
  public static final Duration DEFAULT_SETTLE = Duration.ofMinutes(3);

  /** Window starts are multiples of this (every period divides it). */
  public static final Duration ALIGN = Duration.ofMinutes(5);

  private final Map<String, Instant> last = new HashMap<>();
  private Duration settle;
  private @Nullable Instant floor;
  private @Nullable Instant oldestSeeded;
  private @Nullable Instant coveredUntil;

  /**
   * A window.
   *
   * @param settle how long after the end of its period a point is taken as complete
   * @param floor the newest stored point of every series of the collector (a restart), or null
   */
  public CloudWatchWindow(Duration settle, @Nullable Instant floor) {
    this.settle = Objects.requireNonNull(settle, "settle");
    this.floor = floor;
  }

  /** The settle time. */
  public Duration settle() {
    return settle;
  }

  /** Changes the settle time (an account setting). */
  public void settle(Duration value) {
    this.settle = Objects.requireNonNull(value, "value");
  }

  /** Whether no poll went through yet (the restart backfill is still to come). */
  public boolean first() {
    return coveredUntil == null;
  }

  /**
   * The newest stored point of one series (read from the metric store before the first poll): its
   * points at or before it are not written again, and the first window reaches back to it.
   */
  public void seed(String series, Instant stored) {
    Instant prev = last.get(series);
    if (prev == null || stored.isAfter(prev)) {
      last.put(series, stored);
    }
    if (oldestSeeded == null || stored.isBefore(oldestSeeded)) {
      oldestSeeded = stored;
    }
  }

  /** The current minute: the end of the window of a poll at {@code now}. */
  public static Instant end(Instant now) {
    return now.truncatedTo(ChronoUnit.MINUTES);
  }

  /**
   * The start of the window of a poll ending at {@code end} that runs every {@code interval}.
   *
   * @param align whether the start is aligned to {@link #ALIGN} (periods above one minute)
   */
  public Instant start(Instant end, Duration interval, boolean align) {
    Instant start = end.minus(interval).minus(settle).minus(LATE);
    if (coveredUntil == null) {
      Instant f = oldest();
      if (f != null && f.isBefore(start)) {
        start = f;
      }
    } else {
      Instant c = coveredUntil.minus(settle).minus(LATE);
      if (c.isBefore(start)) {
        start = c;
      }
    }
    Instant oldest = end.minus(MAX_BACKFILL);
    if (start.isBefore(oldest)) {
      start = oldest;
    }
    start = start.truncatedTo(ChronoUnit.MINUTES);
    if (align) {
      long step = ALIGN.toSeconds();
      start = Instant.ofEpochSecond(Math.floorDiv(start.getEpochSecond(), step) * step);
    }
    return start;
  }

  private @Nullable Instant oldest() {
    Instant f = floor;
    Instant s = oldestSeeded;
    if (f == null) {
      return s;
    }
    return s == null || f.isBefore(s) ? f : s;
  }

  /** Whether the point of a period that starts at {@code ts} is complete at {@code now}. */
  public boolean complete(Instant ts, int periodSeconds, Instant now) {
    return !ts.plusSeconds(periodSeconds).plus(settle).isAfter(now);
  }

  /**
   * Whether the point is written: complete, inside the window and after the series' last written
   * time (and the restart floor). Points of one series must be offered oldest first; a taken point
   * becomes the series' last written time.
   */
  public boolean take(String series, Instant ts, int periodSeconds, Instant start, Instant now) {
    if (ts.isBefore(start) || !complete(ts, periodSeconds, now)) {
      return false;
    }
    Instant f = floor;
    if (f != null && !ts.isAfter(f)) {
      return false;
    }
    Instant prev = last.get(series);
    if (prev != null && !ts.isAfter(prev)) {
      return false;
    }
    last.put(series, ts);
    return true;
  }

  /** The last written time of a series, or null. */
  public @Nullable Instant last(String series) {
    return last.get(series);
  }

  /**
   * A poll that ended at {@code end} went through: the next window reaches back to it at least, and
   * series not written for longer than {@link #MAX_BACKFILL} are forgotten (no window reaches their
   * points any more).
   */
  public void succeeded(Instant end) {
    coveredUntil = end;
    Instant cut = end.minus(MAX_BACKFILL).minus(LATE);
    for (Iterator<Instant> it = last.values().iterator(); it.hasNext(); ) {
      if (it.next().isBefore(cut)) {
        it.remove();
      }
    }
  }

  /** The indexes of {@code timestamps} oldest first (the order {@link #take} needs). */
  public static int[] oldestFirst(List<Instant> timestamps) {
    Integer[] idx = new Integer[timestamps.size()];
    for (int i = 0; i < idx.length; i++) {
      idx[i] = i;
    }
    Arrays.sort(idx, Comparator.comparing(timestamps::get));
    int[] out = new int[idx.length];
    for (int i = 0; i < idx.length; i++) {
      out[i] = idx[i];
    }
    return out;
  }

  /** Series with a last written time (tests). */
  public int size() {
    return last.size();
  }
}
