/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import java.time.ZonedDateTime;
import org.springframework.scheduling.support.CronExpression;

/**
 * The gates before the state machine (12 §5.4): a rule is not evaluated outside its active time
 * slots or inside a recurring mute of its own ({@code mute_schedules}), and an instance is not
 * evaluated in its warm-up grace; in all cases the state stays as it is. One-off mutes are
 * maintenance windows since ADR-0010 C-285 (2): evaluation goes on and only the notifications are
 * held ({@link io.argos.server.alert.maintenance.MaintenanceCoverage}).
 */
public final class Gates {

  private Gates() {}

  /** Whether {@code t} is inside one of the rule's active time slots (none: always). */
  public static boolean active(RuleSpec rule, ZonedDateTime t) {
    if (rule.activeTime().isEmpty()) {
      return true;
    }
    for (RuleSpec.ActiveTime a : rule.activeTime()) {
      if (a.contains(t)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code t} is inside a recurring mute: a cron start at most {@code duration} before
   * {@code t} (end exclusive).
   */
  public static boolean scheduleMuted(RuleSpec rule, ZonedDateTime t) {
    for (RuleSpec.MuteSchedule m : rule.muteSchedules()) {
      CronExpression cron = RuleCodec.cron(m.cron());
      if (cron == null) {
        continue;
      }
      ZonedDateTime next = cron.next(t.minus(m.duration()));
      if (next != null && !next.isAfter(t)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether an instance is in its warm-up grace at {@code nowMs}.
   *
   * @param warmupStartMs the instance's warm-up start, -1 when unknown (no session: not warming)
   */
  public static boolean warming(long warmupStartMs, RuleSpec rule, long nowMs) {
    return warmupStartMs >= 0 && nowMs - warmupStartMs < rule.warmupGrace().toMillis();
  }
}
