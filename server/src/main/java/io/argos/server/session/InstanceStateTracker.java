/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.ByeReason;
import io.argos.proto.v1.CloseReason;
import io.argos.proto.v1.Heartbeat;
import io.argos.proto.v1.SessionClose;
import io.argos.server.session.InstanceStateMachine.Decision;
import io.argos.server.session.InstanceStateMachine.Facts;
import io.argos.server.session.InstanceStateMachine.WarnFacts;
import io.argos.server.session.InstanceStateStore.EventRow;
import io.argos.server.session.InstanceStateStore.OpenInstance;
import io.argos.server.session.InstanceStateStore.StateRow;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import io.grpc.Metadata;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The instance states of the server (12 §4.2, F-S28, liveness of ADR-0011 C-320 and C-321): the
 * facts of every instance that is not {@code DOWN} (or has a session), their {@link
 * InstanceStateMachine} decision, and each transition persisted ({@code instances} state columns
 * with {@code status_cause}, and an {@code events} row {@code type = 'state'}, the {@code
 * api.events.Outages} input contract) and published as an {@link InstanceStateChange}.
 *
 * <p>Inputs: the session stream (Hello accepted, heartbeat with {@code dropped_total} and the busy
 * evidence fields, {@code AgentBye}, {@code AgentEvent}, end), the data path (server drops: {@code
 * ACK_PARTIAL_DROP}, a full WAL; the agent's leaked-context counter and the JVM counters of a
 * metric batch), the command router (a heap dump or GC command in flight, busy evidence E5) and the
 * {@code SessionMonitor}'s {@link #tick} every second (silence, configuration drift, periodic state
 * rows). A hook decides at once: a stream that ends without {@code AgentBye} is {@code STALE}
 * before the hook returns, and a heartbeat after a {@code STALE} or {@code BUSY} period makes the
 * instance UP before its ack is sent; the clock rules need the tick.
 *
 * <p>Liveness details (12 §4.2):
 *
 * <ul>
 *   <li>A {@code DOWN} decided from the heartbeat gap while the session is still registered closes
 *       that session with {@code SessionClose{LIVENESS_TIMEOUT}}; the agent reconnects with a new
 *       Hello when it wakes up.
 *   <li>A transition back to {@code UP} or {@code WARN} from {@code STALE}, {@code BUSY} or {@code
 *       DOWN} writes {@code recovered_after_ms} (since the start of the abnormal period) and {@code
 *       confirmed_cause} ({@code gc_pause} or {@code stall} when the recovering heartbeat's longest
 *       pause or tick delay covers at least 60% of the gap, {@code reconnect} for a new Hello,
 *       otherwise {@code unknown}) into its event detail, and {@code max_pause_ms} when the
 *       heartbeat reported one (the {@code pauses[]} value of the API).
 *   <li>Flapping: 5 or more STALE or BUSY periods starting within 10 minutes set the WARN reason
 *       {@value InstanceStateMachine#LIVENESS_FLAP} for 10 minutes after the recovery that counts
 *       the fifth.
 *   <li>At most {@value #MAX_EVENTS_PER_HOUR} state events per instance and hour: a transition
 *       beyond still changes the state, its row and the published change, but writes no {@code
 *       events} row and is counted ({@code argos_session_state_events_suppressed_total}).
 *   <li>While the registry closes every session (the server stops), nothing is decided: the server
 *       ending the streams is no sign of a dead instance. At the next start {@link #restore} holds
 *       the stored states for {@code startup-grace}.
 * </ul>
 *
 * <p>Agent start (F-A26, S-17, ADR-0010 C-240 (1)): the first accepted Hello of a new agent process
 * writes an {@code events} row {@code type = 'start'} (title {@code Agent start}, detail {@code
 * agent_version}). A process is its {@code agent_epoch}: a reconnect with an epoch this server has
 * seen writes none. For an epoch it has not seen, the Hello is a new process when it created the
 * instance, when the instance is tracked under another epoch, or when the instance's stored process
 * start ({@code instances.started_at}, read before the Hello wrote it) differs from {@code
 * AgentHello.process_start_ms}; so after a server restart the same process reconnecting writes
 * none. When the stored start cannot be read (PostgreSQL down) or the agent reports none, no start
 * is written. A {@code start} row is no state transition: {@code api.events.Outages} reads only
 * {@code state} rows of instances.
 *
 * <p>Thread-safe; every hook is short and never blocks: PostgreSQL writes go to the {@link
 * InstanceStateWriter} thread, listeners of the published change must not block. Bounded: an
 * instance is tracked while it has a session or is not {@code DOWN} (sessions are bounded by the
 * Hello checks, {@link #MAX_MODULES} disabled modules per instance, fixed-size evidence and event
 * rings); the start of the abnormal period of at most {@link #MAX_DOWN_REMEMBERED} instances that
 * left tracking while {@code DOWN} is remembered for their recovery detail.
 */
public final class InstanceStateTracker {

  /** Disabled modules remembered per instance (names cut to {@value #MAX_MODULE_CHARS}). */
  public static final int MAX_MODULES = 64;

  /** Characters kept of a module name. */
  public static final int MAX_MODULE_CHARS = 64;

  /** How often the state row of a live instance is refreshed ({@code last_seen_at}, offset). */
  public static final long PERSIST_INTERVAL_MS = 60_000;

  /** A stored offset is refreshed by the next tick once the live one moved this far. */
  public static final long OFFSET_PERSIST_STEP_MS = 100;

  /** Instances in the {@code argos_clock_offset_ms} gauge (largest offsets, 12 §10). */
  public static final int OFFSET_GAUGE_TOP = 50;

  /** State events written per instance and hour at most (12 §4.2, C-321). */
  public static final int MAX_EVENTS_PER_HOUR = 30;

  /** STALE or BUSY periods within {@link #FLAP_WINDOW_MS} that make the instance flap (C-321). */
  public static final int FLAP_PERIODS = 5;

  /** The window of the flap rule and how long the WARN reason stays after it (10 minutes). */
  public static final long FLAP_WINDOW_MS = 10 * 60_000L;

  /** A recovering pause or tick delay covering this share of the gap confirms it (60%). */
  static final int CONFIRM_PERCENT = 60;

  /**
   * Agent processes ({@code agent_epoch}) remembered for the start rule, the least recently seen
   * forgotten beyond it: twice the server's live sessions ({@link HelloService#MAX_SESSIONS}),
   * about 1 MB at most.
   */
  public static final int MAX_SEEN_EPOCHS = 2 * HelloService.MAX_SESSIONS;

  /** Instances that left tracking while DOWN whose abnormal period start is remembered. */
  public static final int MAX_DOWN_REMEMBERED = HelloService.MAX_SESSIONS;

  /** {@code confirmed_cause}: the recovering heartbeat's longest GC pause covers the gap. */
  public static final String CONFIRMED_GC_PAUSE = "gc_pause";

  /** {@code confirmed_cause}: the recovering heartbeat's longest tick delay covers the gap. */
  public static final String CONFIRMED_STALL = "stall";

  /** {@code confirmed_cause}: the agent came back with a new Hello. */
  public static final String CONFIRMED_RECONNECT = "reconnect";

  /** {@code confirmed_cause}: nothing explains the gap. */
  public static final String CONFIRMED_UNKNOWN = "unknown";

  private static final Logger LOG = LoggerFactory.getLogger(InstanceStateTracker.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final long HOUR_MS = 3_600_000L;
  private static final long NEVER = InstanceStateMachine.NEVER;

  private final InstanceStateMachine machine;
  private final SessionRegistry registry;
  private final AgentVersionRange versions;
  private final InstanceStateWriter writer;
  private final Consumer<InstanceStateChange> publisher;
  private final ConcurrentHashMap<Integer, Tracked> tracked = new ConcurrentHashMap<>();
  private final LinkedHashMap<Long, Boolean> seenEpochs =
      new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
          return size() > MAX_SEEN_EPOCHS;
        }
      };
  private final LinkedHashMap<Integer, Long> downPeriods =
      new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Long> eldest) {
          return size() > MAX_DOWN_REMEMBERED;
        }
      };
  private final LongAdder suppressedEvents = new LongAdder();
  private volatile IntPredicate pausingCommands = id -> false;

  /**
   * A tracker.
   *
   * @param machine the rules and the server clock
   * @param registry the live sessions
   * @param versions the accepted agent versions ({@code old_version})
   * @param writer the PostgreSQL writer
   * @param publisher where transitions go (Spring's {@code ApplicationEventPublisher})
   */
  public InstanceStateTracker(
      InstanceStateMachine machine,
      SessionRegistry registry,
      AgentVersionRange versions,
      InstanceStateWriter writer,
      Consumer<InstanceStateChange> publisher) {
    this.machine = Objects.requireNonNull(machine, "machine");
    this.registry = Objects.requireNonNull(registry, "registry");
    this.versions = Objects.requireNonNull(versions, "versions");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.publisher = Objects.requireNonNull(publisher, "publisher");
  }

  /**
   * Sets the busy evidence E5 (12 §4.2): whether an instance has a heap dump or GC command in
   * flight (the command router, wired once at start).
   */
  public void pausingCommands(IntPredicate value) {
    this.pausingCommands = Objects.requireNonNull(value, "value");
  }

  // --- queries ---

  /** The state of {@code instanceId}: {@code DOWN} for an instance that is not tracked. */
  public InstanceState state(int instanceId) {
    Tracked t = tracked.get(instanceId);
    return t == null ? InstanceState.DOWN : t.state;
  }

  /** The reasons of the current state (the WARN conditions while {@code WARN}). */
  public Set<String> reasons(int instanceId) {
    Tracked t = tracked.get(instanceId);
    return t == null ? Set.of() : t.reasons;
  }

  /**
   * The liveness of a tracked instance for the API (14 §4.3 {@code state_cause}, {@code
   * state_since}, {@code liveness}), null for an instance that is not tracked.
   */
  public Liveness liveness(int instanceId) {
    Tracked t = tracked.get(instanceId);
    if (t == null) {
      return null;
    }
    long now = machine.clock().millis();
    synchronized (t) {
      return new Liveness(
          t.state,
          t.cause,
          t.stateSinceMs == NEVER ? null : Instant.ofEpochMilli(t.stateSinceMs),
          t.evidence.pauseMax10m(now),
          t.evidence.heapAfterGcPercent(),
          t.evidence.stallMax10m(now));
    }
  }

  /**
   * The liveness of one instance (14 §4.3).
   *
   * @param state the state
   * @param cause the liveness cause of {@code STALE}, {@code BUSY} and {@code DOWN}, null otherwise
   * @param since when the instance entered {@code state}, null when unknown
   * @param gcPauseMax10mMs the longest GC pause of the last 10 minutes, null when unknown
   * @param heapAfterGcPct the last heap usage after GC in percent, null when unknown
   * @param stallMax10mMs the longest watch tick delay of the last 10 minutes, null when unknown
   */
  public record Liveness(
      InstanceState state,
      String cause,
      Instant since,
      Long gcPauseMax10mMs,
      Double heapAfterGcPct,
      Long stallMax10mMs) {}

  /**
   * The modules the agent of {@code instanceId} reported disabled, sorted (empty if none); null for
   * an instance that is not tracked (unknown).
   */
  public List<String> modulesDisabled(int instanceId) {
    Tracked t = tracked.get(instanceId);
    if (t == null) {
      return null;
    }
    synchronized (t) {
      return List.copyOf(t.modulesDisabled);
    }
  }

  /** Tracked instances per state ({@code DOWN} counts only tracked ones). */
  public Map<InstanceState, Integer> counts() {
    Map<InstanceState, Integer> out = new EnumMap<>(InstanceState.class);
    for (InstanceState s : InstanceState.values()) {
      out.put(s, 0);
    }
    for (Tracked t : tracked.values()) {
      out.merge(t.state, 1, Integer::sum);
    }
    return out;
  }

  /** State events not written because of the hourly cap ({@value #MAX_EVENTS_PER_HOUR}). */
  public long suppressedEvents() {
    return suppressedEvents.sum();
  }

  /**
   * The clock offsets of the live instances with the largest {@code |offset|}, at most {@value
   * #OFFSET_GAUGE_TOP} ({@code argos_clock_offset_ms{instance}}, 12 §10).
   */
  public Map<Integer, Long> topOffsets() {
    return registry.all().stream()
        .sorted(
            Comparator.comparingLong((AgentSession s) -> Math.abs(s.clock().estimateMs()))
                .reversed()
                .thenComparingInt(AgentSession::instanceId))
        .limit(OFFSET_GAUGE_TOP)
        .collect(
            Collectors.toMap(
                AgentSession::instanceId,
                s -> s.clock().estimateMs(),
                (a, b) -> a,
                LinkedHashMap::new));
  }

  // --- session hooks ---

  /**
   * An accepted Hello: the instance is UP (or WARN) now (a reconnect ends a Bye grace, a stream end
   * or a restore); a new agent process also writes a {@code start} event (the class comment).
   */
  public InstanceState onSessionStart(AgentSession s) {
    long now = machine.clock().millis();
    boolean firstSeen = rememberEpoch(s.agentEpoch());
    InstanceStateChange change;
    InstanceState state;
    Tracked t;
    while (true) {
      t = tracked.computeIfAbsent(s.instanceId(), id -> newTracked(id, s.appId(), env(s)));
      synchronized (t) {
        if (t.removed) {
          continue;
        }
        t.appId = s.appId();
        t.env = env(s);
        if (firstSeen && newProcess(t.agentEpoch, s)) {
          firstSeen = false;
          writer.enqueue(
              new EventRow(
                  UUID.randomUUID(),
                  s.appId(),
                  env(s),
                  s.instanceId(),
                  "start",
                  "Agent start",
                  json(Map.of("agent_version", s.agentVersion())),
                  Instant.ofEpochMilli(now)));
        }
        if (t.agentEpoch != s.agentEpoch()) {
          // a new agent process: its modules and kill switch start over
          t.modulesDisabled.clear();
          t.killSwitch = false;
        }
        t.agentEpoch = s.agentEpoch();
        t.byeAtMs = NEVER;
        t.closedAtMs = NEVER;
        t.restoredAtMs = NEVER;
        t.lastHeartbeatMs = s.acceptedAtMs();
        t.heartbeatSeen = true;
        t.lastDroppedTotal = -1;
        t.oldVersion = versions.atLowerBound(s.agentVersion());
        t.recovery = new Recovery(CONFIRMED_RECONNECT, null);
        change = evaluate(t, now, true);
        t.recovery = null;
        state = t.state;
      }
      break;
    }
    publish(change);
    return state;
  }

  /** Records {@code epoch} as seen; true when this server had not seen it (or forgot it). */
  private boolean rememberEpoch(long epoch) {
    synchronized (seenEpochs) {
      return seenEpochs.put(epoch, Boolean.TRUE) == null;
    }
  }

  /**
   * Whether the first Hello of {@code s}'s epoch on this server is a new agent process (the class
   * comment), given the epoch the instance is tracked under ({@code Long.MIN_VALUE}: untracked).
   */
  static boolean newProcess(long trackedEpoch, AgentSession s) {
    long stored = s.storedStartMs();
    if (stored == AgentSession.STARTED_NEW_INSTANCE) {
      return true;
    }
    if (trackedEpoch != Long.MIN_VALUE) {
      return trackedEpoch != s.agentEpoch();
    }
    if (stored == AgentSession.STARTED_UNKNOWN || s.processStartMs() <= 0) {
      return false;
    }
    return stored == AgentSession.STARTED_NONE || stored != s.processStartMs();
  }

  /**
   * A heartbeat of {@code s} received at {@code receivedAtMs} with the agent's cumulative {@code
   * dropped_total} and no busy evidence fields; returns the state for its {@code HeartbeatAck}.
   */
  public InstanceState onHeartbeat(AgentSession s, long receivedAtMs, long droppedTotal) {
    return onHeartbeat(
        s,
        receivedAtMs,
        Heartbeat.newBuilder().setDroppedTotal(droppedTotal).build(),
        droppedTotal);
  }

  /**
   * A heartbeat {@code hb} of {@code s} received at {@code receivedAtMs} (its {@code dropped_total}
   * and the busy evidence fields 10 to 13, ADR-0011 C-320); returns the state for its {@code
   * HeartbeatAck}.
   */
  public InstanceState onHeartbeat(AgentSession s, long receivedAtMs, Heartbeat hb) {
    return onHeartbeat(s, receivedAtMs, hb, hb.getDroppedTotal());
  }

  private InstanceState onHeartbeat(
      AgentSession s, long receivedAtMs, Heartbeat hb, long droppedTotal) {
    Tracked t = tracked.get(s.instanceId());
    if (t == null) {
      onSessionStart(s);
      t = tracked.get(s.instanceId());
      if (t == null) {
        return InstanceState.UP;
      }
    }
    InstanceStateChange change;
    InstanceState state;
    AgentSession close;
    synchronized (t) {
      long gap = Math.max(0, receivedAtMs - t.lastHeartbeatMs);
      long pause = Integer.toUnsignedLong(hb.getGcPauseMaxMs());
      long stall = Integer.toUnsignedLong(hb.getStallMaxMs());
      t.evidence.heartbeat(
          receivedAtMs,
          pause,
          Integer.toUnsignedLong(hb.getGcPauseTotalMs()),
          (int) Math.min(1000, Integer.toUnsignedLong(hb.getHeapAfterGcPermille())),
          stall);
      t.lastHeartbeatMs = Math.max(t.lastHeartbeatMs, receivedAtMs);
      t.heartbeatSeen = true;
      // An agent that keeps beating after its Bye is not shutting down (12 §4.2 grace ends).
      t.byeAtMs = NEVER;
      if (t.lastDroppedTotal >= 0 && droppedTotal > t.lastDroppedTotal) {
        t.lastDropMs = receivedAtMs;
      }
      t.lastDroppedTotal = droppedTotal;
      t.recovery = new Recovery(confirmedCause(gap, pause, stall), Math.max(pause, stall));
      change = evaluate(t, machine.clock().millis(), false);
      t.recovery = null;
      state = t.state;
      close = t.takeClose();
    }
    publish(change);
    closeLiveness(close);
    return state;
  }

  /**
   * The {@code confirmed_cause} of a heartbeat that ends a gap of {@code gapMs} with the longest
   * pause {@code pauseMs} and tick delay {@code stallMs} it reports (12 §4.2).
   */
  static String confirmedCause(long gapMs, long pauseMs, long stallMs) {
    if (gapMs > 0 && pauseMs * 100 >= gapMs * CONFIRM_PERCENT) {
      return CONFIRMED_GC_PAUSE;
    }
    if (gapMs > 0 && stallMs * 100 >= gapMs * CONFIRM_PERCENT) {
      return CONFIRMED_STALL;
    }
    return CONFIRMED_UNKNOWN;
  }

  /**
   * The JVM counters of one metric sample of {@code instanceId} (busy evidence E1, E3, E4 from
   * every agent, C-212 (1)): the GC pause time of the sample in ms (negative: not in the batch),
   * heap used and max in bytes (negative: not in the batch).
   */
  public void onJvmCounters(int instanceId, long pauseMs, double heapUsed, double heapMax) {
    Tracked t = tracked.get(instanceId);
    if (t == null) {
      return;
    }
    synchronized (t) {
      t.evidence.counters(machine.clock().millis(), pauseMs, heapUsed, heapMax);
    }
  }

  /**
   * {@code AgentBye} (12 §4.2, S-17): an {@code events} row {@code type = 'stop'} for the instance
   * and the 5 minute grace; a reconnect inside it never makes the instance DOWN.
   */
  public void onBye(AgentSession s, ByeReason reason) {
    long now = machine.clock().millis();
    Tracked t = tracked.get(s.instanceId());
    if (t == null) {
      return;
    }
    synchronized (t) {
      t.byeAtMs = now;
    }
    String name = reason == null ? "BYE_REASON_UNSPECIFIED" : reason.name();
    writer.enqueue(
        new EventRow(
            UUID.randomUUID(),
            s.appId(),
            env(s),
            s.instanceId(),
            "stop",
            "Agent shutdown",
            json(Map.of("reason", name.toLowerCase(Locale.ROOT))),
            Instant.ofEpochMilli(now)));
  }

  /**
   * {@code AgentEvent}: {@code MODULE_DISABLED} and {@code KILL_SWITCH_ON}/{@code _OFF} change the
   * WARN conditions, {@code QUEUE_DROP_BURST} counts as an agent drop; the others are ignored here.
   */
  public void onEvent(AgentSession s, AgentEvent event) {
    long now = machine.clock().millis();
    Tracked t = tracked.get(s.instanceId());
    if (t == null) {
      return;
    }
    InstanceStateChange change;
    AgentSession close;
    synchronized (t) {
      switch (event.getType()) {
        case MODULE_DISABLED -> {
          String module = SessionStore.cut(event.getModule().strip(), MAX_MODULE_CHARS);
          if (module.isEmpty()) {
            module = "unknown";
          }
          if (t.modulesDisabled.size() < MAX_MODULES || t.modulesDisabled.contains(module)) {
            t.modulesDisabled.add(module);
          }
        }
        case KILL_SWITCH_ON -> t.killSwitch = true;
        case KILL_SWITCH_OFF -> t.killSwitch = false;
        case QUEUE_DROP_BURST -> t.lastDropMs = now;
        default -> {
          return;
        }
      }
      change = evaluate(t, now, false);
      close = t.takeClose();
    }
    publish(change);
    closeLiveness(close);
  }

  /**
   * The session stream of {@code s} ended (cancelled, closed by the server, or after {@code
   * AgentBye}). Without a Bye and without another live session of the instance the instance is
   * {@code STALE} ({@value InstanceStateMachine#STREAM_CLOSED}) at once and {@code DOWN} after
   * {@code down-after-close} (12 §4.2); while every session is being closed (the server stops)
   * nothing is decided.
   */
  public void onSessionEnd(AgentSession s) {
    Tracked t = tracked.get(s.instanceId());
    if (t == null || registry.closingAll()) {
      return;
    }
    long now = machine.clock().millis();
    InstanceStateChange change;
    synchronized (t) {
      if (t.byeAtMs == NEVER
          && registry.find(t.instanceId).isEmpty()
          && t.closedAtMs == NEVER
          && t.state != InstanceState.DOWN) {
        t.closedAtMs = now;
      }
      change = evaluate(t, now, false);
    }
    publish(change);
  }

  /**
   * Instance {@code instanceId} will not come back under its id (a temporary {@code host:pid}
   * instance merged into the existing instance of its new name, 12 §4.3, ADR-0010 C-158 (2)): it
   * stops being tracked without a transition (no state event, no published change: it never went
   * down) and its row is archived ({@code DOWN}, {@code archived_at} now).
   */
  public void retire(int instanceId) {
    Tracked t = tracked.get(instanceId);
    if (t != null) {
      synchronized (t) {
        t.removed = true;
        tracked.remove(instanceId, t);
      }
    }
    writer.archive(instanceId, Instant.ofEpochMilli(machine.clock().millis()));
  }

  // --- data path hooks ---

  /** The server dropped items of {@code instanceId} ({@code ACK_PARTIAL_DROP}, a full WAL). */
  public void onServerDrop(int instanceId) {
    touch(instanceId, t -> t.lastDropMs = machine.clock().millis());
  }

  /** The agent's leaked-context counter of {@code instanceId} grew (PM question 4 assumption). */
  public void onContextLeak(int instanceId) {
    touch(instanceId, t -> t.lastLeakMs = machine.clock().millis());
  }

  private void touch(int instanceId, Consumer<Tracked> update) {
    Tracked t = tracked.get(instanceId);
    if (t == null) {
      return;
    }
    InstanceStateChange change;
    AgentSession close;
    synchronized (t) {
      update.accept(t);
      change = evaluate(t, machine.clock().millis(), false);
      close = t.takeClose();
    }
    publish(change);
    closeLiveness(close);
  }

  // --- monitor ---

  /**
   * Instances the server left up, warning, busy or stale when it stopped (12 §4.2): their stored
   * state is held for {@code startup-grace} after {@code startMs}; without a reconnect by then they
   * are {@code DOWN} ({@value InstanceStateMachine#NO_RECONNECT_AFTER_RESTART}, never STALE first).
   * An instance that already has a session is left alone.
   */
  public void restore(Collection<OpenInstance> open, long startMs) {
    for (OpenInstance o : open) {
      InstanceState stored;
      try {
        stored = InstanceState.valueOf(o.status().strip().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        continue;
      }
      if (stored == InstanceState.DOWN) {
        continue;
      }
      Tracked fresh = newTracked(o.instanceId(), o.appId(), o.env());
      fresh.state = stored;
      fresh.reasons =
          switch (stored) {
            case WARN -> Set.copyOf(o.warnFlags());
            case STALE -> Set.of(InstanceStateMachine.SESSION_LOST);
            case BUSY -> Set.of(InstanceStateMachine.BUSY);
            default -> Set.of();
          };
      fresh.cause = stored.up() ? null : o.statusCause();
      fresh.lastHeartbeatMs = startMs;
      fresh.restoredAtMs = startMs;
      fresh.stateSinceMs = startMs;
      if (!stored.up()) {
        fresh.periodStartMs = startMs;
      }
      fresh.clockOffsetMs = o.clockOffsetMs() == null ? null : o.clockOffsetMs().longValue();
      tracked.putIfAbsent(o.instanceId(), fresh);
    }
  }

  /**
   * Evaluates every instance at the server clock's now (the {@code SessionMonitor}, every second):
   * configuration drift per application, the silence, close, startup and Bye rules, a refreshed
   * state row of each live instance every {@value #PERSIST_INTERVAL_MS} ms; a {@code DOWN} instance
   * without a session stops being tracked. While every session is being closed (the server stops)
   * nothing is decided.
   */
  public void tick() {
    if (registry.closingAll()) {
      return;
    }
    long now = machine.clock().millis();
    for (AgentSession s : registry.all()) {
      if (!tracked.containsKey(s.instanceId())) {
        onSessionStart(s);
      }
    }
    Map<Integer, Boolean> drift = drift(registry.all());
    List<InstanceStateChange> changes = new ArrayList<>();
    List<AgentSession> closes = new ArrayList<>();
    for (Tracked t : tracked.values()) {
      synchronized (t) {
        if (t.removed) {
          continue;
        }
        t.configDrift = drift.getOrDefault(t.instanceId, false);
        InstanceStateChange c = evaluate(t, now, false);
        if (c != null) {
          changes.add(c);
        }
        AgentSession close = t.takeClose();
        if (close != null) {
          closes.add(close);
        }
        boolean live = registry.find(t.instanceId).isPresent();
        if (c == null && live && (now - t.lastPersistMs >= PERSIST_INTERVAL_MS || offsetMoved(t))) {
          persistRow(t, now);
        }
        if (t.state == InstanceState.DOWN && !live && close == null) {
          t.removed = true;
          tracked.remove(t.instanceId, t);
          rememberDown(t);
        }
      }
    }
    for (InstanceStateChange c : changes) {
      publish(c);
    }
    for (AgentSession s : closes) {
      closeLiveness(s);
    }
  }

  /** The configuration drift of each live instance (12 §4.2: hash ≠ the application's majority). */
  static Map<Integer, Boolean> drift(Collection<AgentSession> sessions) {
    Map<Integer, Map<String, Integer>> counts = new HashMap<>();
    for (AgentSession s : sessions) {
      String h = s.configHash();
      if (h != null && !h.isBlank()) {
        counts.computeIfAbsent(s.appId(), k -> new HashMap<>()).merge(h, 1, Integer::sum);
      }
    }
    Map<Integer, String> majority = new HashMap<>();
    counts.forEach(
        (app, byHash) ->
            byHash.entrySet().stream()
                .max(
                    Comparator.comparing(Map.Entry<String, Integer>::getValue)
                        .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                .ifPresent(e -> majority.put(app, e.getKey())));
    Map<Integer, Boolean> out = new HashMap<>();
    for (AgentSession s : sessions) {
      String h = s.configHash();
      String m = majority.get(s.appId());
      out.put(s.instanceId(), h != null && !h.isBlank() && m != null && !h.equals(m));
    }
    return out;
  }

  // --- internals ---

  private Tracked newTracked(int instanceId, int appId, String env) {
    Tracked t = new Tracked(instanceId, appId, env);
    synchronized (downPeriods) {
      Long start = downPeriods.remove(instanceId);
      if (start != null) {
        t.periodStartMs = start;
      }
    }
    return t;
  }

  private void rememberDown(Tracked t) {
    if (t.periodStartMs == NEVER) {
      return;
    }
    synchronized (downPeriods) {
      downPeriods.put(t.instanceId, t.periodStartMs);
    }
  }

  /**
   * Decides under {@code t}'s lock; persists a transition (or a forced row) and returns it. A DOWN
   * decided from the heartbeat gap of a live session marks the session for {@link
   * Tracked#takeClose} ({@code LIVENESS_TIMEOUT}).
   */
  private InstanceStateChange evaluate(Tracked t, long now, boolean forceRow) {
    AgentSession live = registry.find(t.instanceId).orElse(null);
    if (live != null) {
      t.clockOffsetMs = live.clock().estimateMs();
    }
    String evidence =
        t.evidence.cause(
            now, machine.liveness().busyEvidenceWindow().toMillis(), pausing(t.instanceId));
    Facts facts =
        new Facts(
            t.state,
            t.reasons,
            t.cause,
            t.lastHeartbeatMs,
            t.byeAtMs,
            live != null,
            t.closedAtMs,
            t.restoredAtMs,
            evidence,
            new WarnFacts(
                t.clockOffsetMs,
                t.lastDropMs,
                t.oldVersion,
                t.modulesDisabled,
                t.killSwitch,
                t.configDrift,
                t.lastLeakMs,
                t.flapUntilMs));
    Decision d = machine.next(facts, now);
    InstanceState from = t.state;
    if (!from.up() && d.state().up() && t.flapping) {
      // C-321: the period that made the instance flap ended; the WARN reason holds from now on.
      t.flapping = false;
      t.flapUntilMs = now + FLAP_WINDOW_MS;
      d =
          machine.next(
              new Facts(
                  facts.current(),
                  facts.currentReasons(),
                  facts.currentCause(),
                  facts.lastHeartbeatMs(),
                  facts.byeAtMs(),
                  facts.live(),
                  facts.closedAtMs(),
                  facts.restoredAtMs(),
                  facts.busyEvidence(),
                  withFlap(facts.warn(), t.flapUntilMs)),
              now);
    }
    boolean changed = d.state() != from;
    boolean reasonsChanged = !d.reasons().equals(t.reasons);
    boolean causeChanged = !Objects.equals(d.cause(), t.cause);
    t.state = d.state();
    t.reasons = d.reasons();
    t.cause = d.cause();
    if (!changed) {
      if (reasonsChanged || causeChanged || forceRow) {
        persistRow(t, now);
      }
      return null;
    }
    t.stateSinceMs = now;
    if (live != null
        && d.state() == InstanceState.DOWN
        && (InstanceStateMachine.HEARTBEAT_MISSED.equals(d.cause())
            || InstanceStateMachine.BUSY_TIMEOUT.equals(d.cause()))) {
      t.closePending = live;
    }
    Map<String, Object> detail = new LinkedHashMap<>();
    if (!from.up() && d.state().up()) {
      recovered(t, now, detail);
    } else if (from.up() && !d.state().up()) {
      t.periodStartMs = now;
      if (d.state() == InstanceState.STALE || d.state() == InstanceState.BUSY) {
        t.flapStarts[t.flapNext] = now;
        t.flapNext = (t.flapNext + 1) % FLAP_PERIODS;
        t.flapping = flaps(t.flapStarts, now);
      }
    }
    persistRow(t, now);
    Instant at = Instant.ofEpochMilli(now);
    InstanceStateChange change =
        new InstanceStateChange(
            t.instanceId,
            t.appId,
            t.env,
            from,
            d.state(),
            d.reasons(),
            at,
            d.cause(),
            (String) detail.get("confirmed_cause"));
    List<String> sorted = new ArrayList<>(new TreeSet<>(d.reasons()));
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("from", from.name());
    row.put("to", d.state().name());
    row.put("reason", sorted.isEmpty() ? "recovered" : sorted.get(0));
    row.put("reasons", sorted);
    if (d.cause() != null) {
      row.put("cause", d.cause());
    }
    row.putAll(detail);
    if (allowEvent(t, now)) {
      writer.enqueue(
          new EventRow(
              UUID.randomUUID(),
              t.appId,
              t.env,
              t.instanceId,
              "state",
              "Instance " + from.name() + " to " + d.state().name(),
              json(row),
              at));
    } else {
      suppressedEvents.increment();
    }
    return change;
  }

  /** The recovery detail (12 §4.2) of a transition back to UP or WARN. */
  private static void recovered(Tracked t, long now, Map<String, Object> detail) {
    Recovery r = t.recovery;
    if (t.periodStartMs != NEVER) {
      detail.put("recovered_after_ms", Math.max(0, now - t.periodStartMs));
      detail.put("confirmed_cause", r == null ? CONFIRMED_UNKNOWN : r.cause());
      if (r != null && r.maxPauseMs() != null && r.maxPauseMs() > 0) {
        detail.put("max_pause_ms", r.maxPauseMs());
      }
    }
    t.periodStartMs = NEVER;
  }

  /**
   * Whether the period starts in {@code starts} (the last {@value #FLAP_PERIODS}) all lie within
   * {@link #FLAP_WINDOW_MS} of {@code now} (C-321).
   */
  static boolean flaps(long[] starts, long now) {
    int recent = 0;
    for (long start : starts) {
      if (start != NEVER && now - start < FLAP_WINDOW_MS) {
        recent++;
      }
    }
    return recent >= FLAP_PERIODS;
  }

  private static WarnFacts withFlap(WarnFacts w, long flapUntilMs) {
    return new WarnFacts(
        w.clockOffsetMs(),
        w.lastDropMs(),
        w.oldVersion(),
        w.modulesDisabled(),
        w.killSwitch(),
        w.configDrift(),
        w.lastLeakMs(),
        flapUntilMs);
  }

  /** Whether one more state event of {@code t} fits the hourly cap (records it when it does). */
  private static boolean allowEvent(Tracked t, long now) {
    long oldest = t.eventTimes[t.eventNext];
    if (oldest != NEVER && now - oldest < HOUR_MS) {
      return false;
    }
    t.eventTimes[t.eventNext] = now;
    t.eventNext = (t.eventNext + 1) % MAX_EVENTS_PER_HOUR;
    return true;
  }

  private boolean pausing(int instanceId) {
    try {
      return pausingCommands.test(instanceId);
    } catch (RuntimeException e) {
      LOG.debug("The commands in flight of instance {} are unknown", instanceId, e);
      return false;
    }
  }

  /**
   * Closes {@code s} with {@code SessionClose{LIVENESS_TIMEOUT}} after a DOWN from the heartbeat
   * gap (12 §4.2); called without any instance lock held.
   */
  private void closeLiveness(AgentSession s) {
    if (s == null) {
      return;
    }
    try {
      registry.unregister(s);
      SessionClose close =
          SessionClose.newBuilder()
              .setReason(CloseReason.LIVENESS_TIMEOUT)
              .setMessage("No heartbeat: the instance is DOWN; reconnect with a new Hello")
              .build();
      s.stream().close(close, RegistrySessionMessenger.endStatus(close), new Metadata());
    } catch (RuntimeException e) {
      LOG.warn("Closing the session of instance {} after its DOWN failed", s.instanceId(), e);
    }
  }

  /** Whether the offset moved {@value #OFFSET_PERSIST_STEP_MS} ms or more since it was stored. */
  private static boolean offsetMoved(Tracked t) {
    if (t.clockOffsetMs == null) {
      return false;
    }
    return t.persistedOffsetMs == null
        || Math.abs(t.clockOffsetMs - t.persistedOffsetMs) >= OFFSET_PERSIST_STEP_MS;
  }

  private void persistRow(Tracked t, long now) {
    t.lastPersistMs = now;
    t.persistedOffsetMs = t.clockOffsetMs;
    List<String> flags =
        t.state == InstanceState.WARN ? new ArrayList<>(new TreeSet<>(t.reasons)) : List.of();
    Integer offset =
        t.clockOffsetMs == null
            ? null
            : (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, t.clockOffsetMs));
    Instant seen = t.heartbeatSeen ? Instant.ofEpochMilli(t.lastHeartbeatMs) : null;
    writer.enqueue(
        new StateRow(
            t.instanceId, t.state.name(), flags, offset, seen, t.state.up() ? null : t.cause));
  }

  private void publish(InstanceStateChange change) {
    if (change == null) {
      return;
    }
    try {
      publisher.accept(change);
    } catch (RuntimeException e) {
      LOG.error("A listener of instance state changes failed", e);
    }
  }

  private static String env(AgentSession s) {
    return s.app().env();
  }

  private static String json(Map<String, ?> value) {
    return JSON.writeValueAsString(value);
  }

  /**
   * What the hook that decides knows about a recovery: the {@code confirmed_cause} and the longest
   * pause or tick delay of the recovering heartbeat (null for a Hello).
   */
  private record Recovery(String cause, Long maxPauseMs) {}

  /** The facts of one instance; guarded by its own monitor (state and reasons read without). */
  private static final class Tracked {
    final int instanceId;
    int appId;
    String env;
    volatile InstanceState state = InstanceState.DOWN;
    volatile Set<String> reasons = Set.of();
    String cause;
    long stateSinceMs = NEVER;
    long lastHeartbeatMs;
    boolean heartbeatSeen;
    long byeAtMs = NEVER;
    long closedAtMs = NEVER;
    long restoredAtMs = NEVER;
    long periodStartMs = NEVER;
    long agentEpoch = Long.MIN_VALUE;
    long lastDroppedTotal = -1;
    long lastDropMs = NEVER;
    boolean oldVersion;
    final TreeSet<String> modulesDisabled = new TreeSet<>();
    boolean killSwitch;
    boolean configDrift;
    long lastLeakMs = NEVER;
    long flapUntilMs = NEVER;
    boolean flapping;
    final long[] flapStarts = filled(FLAP_PERIODS);
    int flapNext;
    final long[] eventTimes = filled(MAX_EVENTS_PER_HOUR);
    int eventNext;
    final LivenessEvidence evidence = new LivenessEvidence();
    Recovery recovery;
    AgentSession closePending;
    Long clockOffsetMs;
    Long persistedOffsetMs;
    long lastPersistMs = Long.MIN_VALUE / 2;
    boolean removed;

    Tracked(int instanceId, int appId, String env) {
      this.instanceId = instanceId;
      this.appId = appId;
      this.env = env;
    }

    /** The session to close with {@code LIVENESS_TIMEOUT}, once. */
    AgentSession takeClose() {
      AgentSession s = closePending;
      closePending = null;
      return s;
    }

    private static long[] filled(int n) {
      long[] a = new long[n];
      Arrays.fill(a, NEVER);
      return a;
    }
  }
}
