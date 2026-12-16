/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The shared CloudWatch window of the RDS poller and the AWS account runner (ADR-0011 C-347 (1),
 * docs/27 section 3.1 item 8.1).
 */
@Tag("req:C-347")
class CloudWatchWindowTest {

  private static final Instant T0 = Instant.parse("2026-12-16T03:00:00Z");
  private static final Duration SETTLE = Duration.ofMinutes(3);

  @Test
  @DisplayName(
      "T-SV-950a the window reaches back interval + settle + 10 min from the current minute,"
          + " aligned to 5 minutes; after a failed poll back to the end of the last good one; never"
          + " more than 3 hours")
  void windowStart() {
    CloudWatchWindow w = new CloudWatchWindow(SETTLE, null);
    Instant now = T0.plusSeconds(42);
    Instant end = CloudWatchWindow.end(now);
    assertThat(end).isEqualTo(T0);
    // 600 s (two intervals of 300 s) + 3 + 10 minutes = 23 minutes, aligned down to 02:35.
    assertThat(w.start(end, Duration.ofMinutes(10), true))
        .isEqualTo(Instant.parse("2026-12-16T02:35:00Z"));
    // Unaligned (the RDS poller): the minute.
    assertThat(w.start(end, Duration.ofMinutes(1), false))
        .isEqualTo(Instant.parse("2026-12-16T02:46:00Z"));
    w.succeeded(end);
    // An hour of failed polls: the next window reaches back to the last good end.
    Instant later = T0.plus(Duration.ofHours(1));
    assertThat(w.start(later, Duration.ofMinutes(10), true))
        .isEqualTo(Instant.parse("2026-12-16T02:45:00Z"));
    // Five hours: 3 hours at most.
    Instant much = T0.plus(Duration.ofHours(5));
    assertThat(w.start(much, Duration.ofMinutes(10), true))
        .isEqualTo(much.minus(Duration.ofHours(3)));
  }

  @Test
  @DisplayName(
      "T-SV-950b every completed point after the series' last written time is written once; a"
          + " period whose end + settle is after now is held and written by a later poll")
  void completedPoints() {
    CloudWatchWindow w = new CloudWatchWindow(SETTLE, null);
    Instant now = T0;
    Instant start = w.start(CloudWatchWindow.end(now), Duration.ofMinutes(10), true);
    List<Instant> points =
        List.of(
            T0.minus(Duration.ofMinutes(4)),
            T0.minus(Duration.ofMinutes(5)),
            T0.minus(Duration.ofMinutes(6)),
            T0.minus(Duration.ofMinutes(10)));
    int taken = 0;
    for (int i : CloudWatchWindow.oldestFirst(points)) {
      if (w.take("s", points.get(i), 60, start, now)) {
        taken++;
      }
    }
    // 02:50, 02:54 and 02:55 are complete (end + 3 min <= 03:00); 02:56 ends at 02:57 + 3 = 03:00:
    // complete too. All four, oldest first.
    assertThat(taken).isEqualTo(4);
    assertThat(w.last("s")).isEqualTo(T0.minus(Duration.ofMinutes(4)));
    // The same points again: nothing.
    for (Instant p : points) {
      assertThat(w.take("s", p, 60, start, now)).isFalse();
    }
    // A five-minute Sum that ended a minute ago is not complete: held.
    Instant partial = T0.minus(Duration.ofMinutes(6));
    assertThat(w.complete(partial, 300, now)).isFalse();
    assertThat(w.take("sum", partial, 300, start, now)).isFalse();
    assertThat(w.last("sum")).isNull();
    // Two minutes later it is, and it is written then.
    Instant later = now.plus(Duration.ofMinutes(2));
    assertThat(w.take("sum", partial, 300, start, later)).isTrue();
    // A point before the window start is not written.
    assertThat(w.take("old", start.minusSeconds(60), 60, start, now)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-950c after a restart the newest stored points (seeded) are never written again and the"
          + " first window reaches back to the oldest of them (at most 3 hours); the settle time"
          + " follows the account setting")
  void restartBackfill() {
    CloudWatchWindow w = new CloudWatchWindow(SETTLE, null);
    assertThat(w.first()).isTrue();
    w.seed("a", T0.minus(Duration.ofMinutes(95)));
    w.seed("b", T0.minus(Duration.ofMinutes(40)));
    Instant end = CloudWatchWindow.end(T0);
    assertThat(w.start(end, Duration.ofMinutes(10), true))
        .isEqualTo(T0.minus(Duration.ofMinutes(95)));
    assertThat(
            w.take("a", T0.minus(Duration.ofMinutes(95)), 60, end.minus(Duration.ofHours(3)), T0))
        .isFalse();
    assertThat(
            w.take("a", T0.minus(Duration.ofMinutes(94)), 60, end.minus(Duration.ofHours(3)), T0))
        .isTrue();
    // A seed older than 3 hours: the window stops at 3 hours.
    CloudWatchWindow old = new CloudWatchWindow(SETTLE, null);
    old.seed("a", T0.minus(Duration.ofHours(7)));
    assertThat(old.start(end, Duration.ofMinutes(10), true))
        .isEqualTo(end.minus(Duration.ofHours(3)));
    // The RDS poller's floor (its target's newest point) works the same way.
    CloudWatchWindow rds = new CloudWatchWindow(Duration.ZERO, T0.minus(Duration.ofMinutes(30)));
    assertThat(
            rds.take("x", T0.minus(Duration.ofMinutes(30)), 60, T0.minus(Duration.ofHours(1)), T0))
        .isFalse();
    assertThat(
            rds.take("x", T0.minus(Duration.ofMinutes(29)), 60, T0.minus(Duration.ofHours(1)), T0))
        .isTrue();
    w.settle(Duration.ofMinutes(15));
    assertThat(w.settle()).isEqualTo(Duration.ofMinutes(15));
    assertThat(w.complete(T0.minus(Duration.ofMinutes(10)), 60, T0)).isFalse();
    assertThat(w.complete(T0.minus(Duration.ofMinutes(16)), 60, T0)).isTrue();
  }
}
