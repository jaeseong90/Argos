/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import io.argos.server.session.api.InstanceState;
import java.time.Clock;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The instance state rules of 12 §4.2 (F-S28, ADR-0009 C-8, liveness of ADR-0011 C-320 and C-321,
 * user-approved 2026-12-08) as pure functions of the facts the server knows about one instance; no
 * thread, no storage (the {@link InstanceStateTracker} keeps the facts, the {@code SessionMonitor}
 * calls it every second and the session hooks at once).
 *
 * <ul>
 *   <li>{@code STALE} (UI "Suspected down"): the session stream ended without {@code AgentBye} (at
 *       once, cause {@value #STREAM_CLOSED}), or no heartbeat for {@link Liveness#suspectAfter} (12
 *       s) and no busy evidence (cause {@value #HEARTBEAT_MISSED});
 *   <li>{@code BUSY} (UI "Busy"): no heartbeat for {@link Liveness#suspectAfter} while busy
 *       evidence of the last {@link Liveness#busyEvidenceWindow} holds (cause {@value
 *       #GC_PRESSURE}, {@value #STALL} or {@value #COMMAND}, computed by the tracker);
 *   <li>{@code DOWN}: {@link Liveness#downAfterClose} (15 s) after a stream end without a
 *       reconnect, {@link Liveness#downAfter} (20 s) without a heartbeat and without evidence,
 *       {@link Liveness#busyMax} (60 s) without a heartbeat while busy (cause {@value
 *       #BUSY_TIMEOUT}), the {@code AgentBye} grace (5 minutes, S-17) without a reconnect (cause
 *       {@value #AGENT_BYE}), or {@link Liveness#startupGrace} (60 s) after a server start without
 *       a reconnect (cause {@value #NO_RECONNECT_AFTER_RESTART}, no STALE before). DOWN stays until
 *       a heartbeat or a Hello;
 *   <li>{@code UP}/{@code WARN}: a live session with a heartbeat younger than {@link
 *       Liveness#suspectAfter}, {@code WARN} while one of the {@link #warnFlags WARN conditions}
 *       holds.
 * </ul>
 *
 * During the Bye grace the state of the moment of the Bye is held (12 §4.2: STALE requires "no
 * AgentBye"); during the startup grace an instance restored from PostgreSQL keeps its stored state.
 * Boundaries are inclusive: 12 s of silence is {@code STALE}, 11.999 s is not; 20 s is {@code
 * DOWN}; a Bye exactly 5 minutes old is {@code DOWN}.
 */
public final class InstanceStateMachine {

  /** Default seconds without a heartbeat before {@code STALE} or {@code BUSY} (C-320). */
  public static final long SUSPECT_AFTER_S = 12;

  /** The former name of {@link #SUSPECT_AFTER_S}. */
  public static final long STALE_AFTER_S = SUSPECT_AFTER_S;

  /** Default seconds without a heartbeat before {@code DOWN} without busy evidence (C-320). */
  public static final long DOWN_AFTER_S = 20;

  /** Default seconds after a stream end without {@code AgentBye} before {@code DOWN} (C-320). */
  public static final long DOWN_AFTER_CLOSE_S = 15;

  /** Default seconds {@code BUSY} lasts at most before {@code DOWN} (C-320). */
  public static final long BUSY_MAX_S = 60;

  /** Default minutes busy evidence stays valid (C-320). */
  public static final long BUSY_EVIDENCE_WINDOW_MIN = 10;

  /** Seconds after an {@code AgentBye} before {@code DOWN} without a reconnect (S-17). */
  public static final long BYE_GRACE_S = 300;

  /** Default seconds after a server start before an instance without a session is DOWN. */
  public static final long STARTUP_GRACE_S = 60;

  /** Clock offsets from this size on are a WARN condition (12 §4.2, D-02). */
  public static final long SKEW_WARN_MS = 1_000;

  /** How long a drop, an agent drop burst or a context leak keeps the instance WARN (12 §4.2). */
  public static final Duration RECENT = Duration.ofMinutes(5);

  /** WARN: {@code |clock offset| >= 1,000 ms} (D-02). */
  public static final String CLOCK_SKEW = "clock_skew";

  /** WARN: agent or server drops in the last 5 minutes. */
  public static final String DROPS = "drops";

  /** WARN: the agent version is the lowest one the server accepts (12 §4.2 "호환 범위 하한"). */
  public static final String OLD_VERSION = "old_version";

  /** WARN: the agent disabled an instrumentation module ({@code MODULE_DISABLED}, F-A15). */
  public static final String MODULE_DISABLED = "module_disabled";

  /** WARN: the agent's kill switch is on ({@code KILL_SWITCH_ON} until {@code KILL_SWITCH_OFF}). */
  public static final String KILL_SWITCH = "kill_switch";

  /** WARN: the configuration hash differs from the majority of the application's instances. */
  public static final String CONFIG_DRIFT = "config_drift";

  /** WARN: the agent's leaked-context counter grew in the last 5 minutes (01 F-S28). */
  public static final String CONTEXT_LEAK = "context_leak";

  /**
   * WARN (C-321): 5 or more STALE or BUSY periods within 10 minutes; held for 10 minutes after the
   * last one.
   */
  public static final String LIVENESS_FLAP = "liveness_flap";

  /** STALE/DOWN reason: connection or heartbeats lost (the {@code Outages} reason). */
  public static final String SESSION_LOST = "session_lost";

  /** DOWN reason and cause: the grace after an {@code AgentBye} ended without a reconnect. */
  public static final String AGENT_BYE = "agent_bye";

  /** BUSY reason (C-320). */
  public static final String BUSY = "busy";

  /** Cause: the session stream ended without {@code AgentBye}. */
  public static final String STREAM_CLOSED = "stream_closed";

  /** Cause: no heartbeat for {@code suspect-after}, no busy evidence. */
  public static final String HEARTBEAT_MISSED = "heartbeat_missed";

  /** Cause: busy evidence E1, E3 or E4 (long GC pause, full heap after GC, GC time ratio). */
  public static final String GC_PRESSURE = "gc_pressure";

  /** Cause: busy evidence E2 (a stall of the agent's watch tick). */
  public static final String STALL = "stall";

  /** Cause: busy evidence E5 (a heap dump or GC command in flight). */
  public static final String COMMAND = "command";

  /** Cause: {@code BUSY} for {@code busy-max}. */
  public static final String BUSY_TIMEOUT = "busy_timeout";

  /** Cause: no reconnect within {@code startup-grace} of a server start. */
  public static final String NO_RECONNECT_AFTER_RESTART = "no_reconnect_after_restart";

  /** Every WARN condition, in the order of 12 §4.2 and 01 F-S28. */
  public static final List<String> WARN_FLAGS =
      List.of(
          CLOCK_SKEW,
          DROPS,
          OLD_VERSION,
          MODULE_DISABLED,
          KILL_SWITCH,
          CONFIG_DRIFT,
          CONTEXT_LEAK,
          LIVENESS_FLAP);

  /** Every liveness cause ({@code instances.status_cause}, API {@code state_cause}). */
  public static final List<String> CAUSES =
      List.of(
          STREAM_CLOSED,
          HEARTBEAT_MISSED,
          GC_PRESSURE,
          STALL,
          COMMAND,
          BUSY_TIMEOUT,
          NO_RECONNECT_AFTER_RESTART,
          AGENT_BYE);

  /** No {@code AgentBye} / no event time. */
  public static final long NEVER = Long.MIN_VALUE;

  private final Clock clock;
  private final Liveness liveness;
  private final long suspectAfterMs;
  private final long downAfterMs;
  private final long downAfterCloseMs;
  private final long busyMaxMs;
  private final long byeGraceMs;
  private final long startupGraceMs;
  private final long skewWarnMs;

  /** The rules of 12 §4.2 with the default durations and the server clock {@code clock}. */
  public InstanceStateMachine(Clock clock) {
    this(clock, Liveness.DEFAULTS, SKEW_WARN_MS);
  }

  /** The rules with configured durations ({@code argos.collector.*}, 12 §4.2). */
  public InstanceStateMachine(Clock clock, Liveness liveness, long skewWarnMs) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.liveness = Objects.requireNonNull(liveness, "liveness");
    this.suspectAfterMs = liveness.suspectAfter().toMillis();
    this.downAfterMs = liveness.downAfter().toMillis();
    this.downAfterCloseMs = liveness.downAfterClose().toMillis();
    this.busyMaxMs = liveness.busyMax().toMillis();
    this.byeGraceMs = liveness.byeGrace().toMillis();
    this.startupGraceMs = liveness.startupGrace().toMillis();
    this.skewWarnMs = skewWarnMs;
    if (!(suspectAfterMs > 0
        && suspectAfterMs < downAfterMs
        && downAfterCloseMs > 0
        && downAfterMs < busyMaxMs
        && byeGraceMs > 0
        && startupGraceMs > 0)) {
      throw new IllegalArgumentException(
          "0 < suspect-after < down-after < busy-max, down-after-close, bye-grace and"
              + " startup-grace > 0");
    }
  }

  /** The server clock. */
  public Clock clock() {
    return clock;
  }

  /** The durations of the rules. */
  public Liveness liveness() {
    return liveness;
  }

  /** The next state of {@code facts} now. */
  public Decision next(Facts facts) {
    return next(facts, clock.millis());
  }

  /** The next state of {@code facts} at server time {@code nowMs}. */
  public Decision next(Facts facts, long nowMs) {
    if (facts.byeAtMs() != NEVER) {
      if (nowMs - facts.byeAtMs() >= byeGraceMs) {
        return new Decision(InstanceState.DOWN, Set.of(AGENT_BYE), AGENT_BYE);
      }
      return hold(facts);
    }
    long silence = nowMs - facts.lastHeartbeatMs();
    if (!facts.live()) {
      if (facts.current() == InstanceState.DOWN) {
        return hold(facts);
      }
      if (facts.restoredAtMs() != NEVER) {
        if (nowMs - facts.restoredAtMs() >= startupGraceMs) {
          return new Decision(InstanceState.DOWN, Set.of(SESSION_LOST), NO_RECONNECT_AFTER_RESTART);
        }
        return hold(facts);
      }
      if (facts.closedAtMs() != NEVER) {
        if (nowMs - facts.closedAtMs() >= downAfterCloseMs) {
          return new Decision(InstanceState.DOWN, Set.of(SESSION_LOST), STREAM_CLOSED);
        }
        // A close never delays the silence rule (the earlier deadline wins).
        if (facts.busyEvidence() == null ? silence >= downAfterMs : silence >= busyMaxMs) {
          return new Decision(
              InstanceState.DOWN,
              Set.of(SESSION_LOST),
              facts.busyEvidence() == null ? HEARTBEAT_MISSED : BUSY_TIMEOUT);
        }
        return new Decision(InstanceState.STALE, Set.of(SESSION_LOST), STREAM_CLOSED);
      }
      // No session and no known end (a transitional moment): the silence rules, no evidence.
      if (silence >= downAfterMs) {
        return new Decision(InstanceState.DOWN, Set.of(SESSION_LOST), HEARTBEAT_MISSED);
      }
      if (silence >= suspectAfterMs) {
        return new Decision(InstanceState.STALE, Set.of(SESSION_LOST), HEARTBEAT_MISSED);
      }
      return hold(facts);
    }
    if (silence < suspectAfterMs) {
      Set<String> warn = warnFlags(facts.warn(), nowMs);
      return warn.isEmpty()
          ? new Decision(InstanceState.UP, Set.of(), null)
          : new Decision(InstanceState.WARN, warn, null);
    }
    String evidence = facts.busyEvidence();
    if (evidence == null) {
      if (silence >= downAfterMs) {
        return new Decision(InstanceState.DOWN, Set.of(SESSION_LOST), HEARTBEAT_MISSED);
      }
      return new Decision(InstanceState.STALE, Set.of(SESSION_LOST), HEARTBEAT_MISSED);
    }
    if (silence >= busyMaxMs) {
      return new Decision(InstanceState.DOWN, Set.of(SESSION_LOST), BUSY_TIMEOUT);
    }
    return new Decision(InstanceState.BUSY, Set.of(BUSY), evidence);
  }

  /**
   * The WARN conditions that hold at {@code nowMs} (12 §4.2 and 01 F-S28, the PM question 4
   * assumption of WO-22: their union), sorted by name.
   */
  public Set<String> warnFlags(WarnFacts w, long nowMs) {
    TreeSet<String> flags = new TreeSet<>();
    if (w.clockOffsetMs() != null && Math.abs(w.clockOffsetMs()) >= skewWarnMs) {
      flags.add(CLOCK_SKEW);
    }
    if (recent(w.lastDropMs(), nowMs)) {
      flags.add(DROPS);
    }
    if (w.oldVersion()) {
      flags.add(OLD_VERSION);
    }
    if (!w.modulesDisabled().isEmpty()) {
      flags.add(MODULE_DISABLED);
    }
    if (w.killSwitch()) {
      flags.add(KILL_SWITCH);
    }
    if (w.configDrift()) {
      flags.add(CONFIG_DRIFT);
    }
    if (recent(w.lastLeakMs(), nowMs)) {
      flags.add(CONTEXT_LEAK);
    }
    if (w.flapUntilMs() != NEVER && nowMs < w.flapUntilMs()) {
      flags.add(LIVENESS_FLAP);
    }
    return Collections.unmodifiableSet(flags);
  }

  private static boolean recent(long atMs, long nowMs) {
    return atMs != NEVER && nowMs - atMs < RECENT.toMillis();
  }

  private static Decision hold(Facts facts) {
    return new Decision(facts.current(), facts.currentReasons(), facts.currentCause());
  }

  /**
   * The durations of the liveness rules (12 §4.2 settings; {@code argos.collector.*}).
   *
   * @param suspectAfter silence before {@code STALE} or {@code BUSY} ({@code suspect-after})
   * @param downAfter silence before {@code DOWN} without busy evidence
   * @param downAfterClose time after a stream end without Bye before {@code DOWN}
   * @param busyMax silence before {@code DOWN} while busy
   * @param busyEvidenceWindow how long busy evidence stays valid
   * @param byeGrace the {@code AgentBye} grace (S-17)
   * @param startupGrace time after the server start before an instance without a session is DOWN
   */
  public record Liveness(
      Duration suspectAfter,
      Duration downAfter,
      Duration downAfterClose,
      Duration busyMax,
      Duration busyEvidenceWindow,
      Duration byeGrace,
      Duration startupGrace) {

    /** The defaults of 12 §4.2 (C-320). */
    public static final Liveness DEFAULTS =
        new Liveness(
            Duration.ofSeconds(SUSPECT_AFTER_S),
            Duration.ofSeconds(DOWN_AFTER_S),
            Duration.ofSeconds(DOWN_AFTER_CLOSE_S),
            Duration.ofSeconds(BUSY_MAX_S),
            Duration.ofMinutes(BUSY_EVIDENCE_WINDOW_MIN),
            Duration.ofSeconds(BYE_GRACE_S),
            Duration.ofSeconds(STARTUP_GRACE_S));

    /** Validates. */
    public Liveness {
      Objects.requireNonNull(suspectAfter, "suspectAfter");
      Objects.requireNonNull(downAfter, "downAfter");
      Objects.requireNonNull(downAfterClose, "downAfterClose");
      Objects.requireNonNull(busyMax, "busyMax");
      Objects.requireNonNull(busyEvidenceWindow, "busyEvidenceWindow");
      Objects.requireNonNull(byeGrace, "byeGrace");
      Objects.requireNonNull(startupGrace, "startupGrace");
    }
  }

  /**
   * What the server knows about one instance.
   *
   * @param current the current state
   * @param currentReasons the reasons of the current state
   * @param currentCause the liveness cause of the current state, null while UP or WARN
   * @param lastHeartbeatMs server time of the last heartbeat (the ServerHello before the first)
   * @param byeAtMs server time of the {@code AgentBye} of the last session, {@link #NEVER} without
   * @param live whether the instance has a session in the registry
   * @param closedAtMs server time its last session stream ended without {@code AgentBye}, {@link
   *     #NEVER} while a session is live or when none ended
   * @param restoredAtMs the server start for an instance restored from PostgreSQL that has not
   *     reconnected since, {@link #NEVER} otherwise
   * @param busyEvidence the busy cause that holds now ({@link #GC_PRESSURE}, {@link #STALL}, {@link
   *     #COMMAND}), null without evidence
   * @param warn the inputs of the WARN conditions
   */
  public record Facts(
      InstanceState current,
      Set<String> currentReasons,
      String currentCause,
      long lastHeartbeatMs,
      long byeAtMs,
      boolean live,
      long closedAtMs,
      long restoredAtMs,
      String busyEvidence,
      WarnFacts warn) {

    /** Validates and copies. */
    public Facts {
      Objects.requireNonNull(current, "current");
      currentReasons = currentReasons == null ? Set.of() : Set.copyOf(currentReasons);
      Objects.requireNonNull(warn, "warn");
    }

    /**
     * Facts without a liveness cause, stream end, restore or busy evidence (the WARN and silence
     * rules alone).
     */
    public Facts(
        InstanceState current,
        Set<String> currentReasons,
        long lastHeartbeatMs,
        long byeAtMs,
        boolean live,
        WarnFacts warn) {
      this(current, currentReasons, null, lastHeartbeatMs, byeAtMs, live, NEVER, NEVER, null, warn);
    }
  }

  /**
   * The inputs of the WARN conditions of one instance.
   *
   * @param clockOffsetMs the session's clock offset (server − agent, C-139), null when unknown
   * @param lastDropMs server time of the last agent or server drop, {@link #NEVER} without
   * @param oldVersion whether the agent version is the lowest accepted one
   * @param modulesDisabled modules the agent reported disabled
   * @param killSwitch whether the agent's kill switch is on
   * @param configDrift whether the configuration hash differs from the application's majority
   * @param lastLeakMs server time of the last growth of the leaked-context counter, {@link #NEVER}
   *     without
   * @param flapUntilMs server time until which {@link #LIVENESS_FLAP} holds, {@link #NEVER} without
   */
  public record WarnFacts(
      Long clockOffsetMs,
      long lastDropMs,
      boolean oldVersion,
      Set<String> modulesDisabled,
      boolean killSwitch,
      boolean configDrift,
      long lastLeakMs,
      long flapUntilMs) {

    /** No WARN input. */
    public static final WarnFacts NONE =
        new WarnFacts(null, NEVER, false, Set.of(), false, false, NEVER, NEVER);

    /** Validates and copies. */
    public WarnFacts {
      modulesDisabled = modulesDisabled == null ? Set.of() : Set.copyOf(modulesDisabled);
    }

    /** The WARN inputs without a liveness flap. */
    public WarnFacts(
        Long clockOffsetMs,
        long lastDropMs,
        boolean oldVersion,
        Set<String> modulesDisabled,
        boolean killSwitch,
        boolean configDrift,
        long lastLeakMs) {
      this(
          clockOffsetMs,
          lastDropMs,
          oldVersion,
          modulesDisabled,
          killSwitch,
          configDrift,
          lastLeakMs,
          NEVER);
    }
  }

  /**
   * The outcome of {@link #next}.
   *
   * @param state the state
   * @param reasons the reasons ({@link io.argos.server.session.api.InstanceStateChange#reasons})
   * @param cause the liveness cause of {@code STALE}, {@code BUSY} and {@code DOWN} ({@link
   *     #CAUSES}), null for {@code UP} and {@code WARN}
   */
  public record Decision(InstanceState state, Set<String> reasons, String cause) {

    /** Validates and copies. */
    public Decision {
      Objects.requireNonNull(state, "state");
      reasons = reasons == null ? Set.of() : Set.copyOf(reasons);
    }

    /** A decision without a liveness cause. */
    public Decision(InstanceState state, Set<String> reasons) {
      this(state, reasons, null);
    }
  }
}
