/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.events;

import io.argos.server.storage.postgres.catalog.CatalogRepository.StateEventRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Collection outages and application pauses from state events (D-18, C-5; 14 §4.4 {@code outages}
 * and {@code pauses}, §4.15; ADR-0011 C-321): the time spans in which data could not be collected,
 * so that the UI shades them and does not read them as 0, and the spans in which an instance was
 * alive but paused (BUSY), drawn differently.
 *
 * <p>The input contract (the writer is the server's instance state machine, {@code
 * session.InstanceStateTracker}, for instance states and the server's start and stop events):
 *
 * <ul>
 *   <li>an instance state transition is an {@code events} row {@code type = 'state'} with its
 *       {@code instance_id} and {@code detail = {"from": ..., "to": "UP|WARN|BUSY|STALE|DOWN",
 *       "reason": ..., "cause": ..., "max_pause_ms": ...}};
 *   <li>a period of an instance is a run of abnormal states ({@code STALE}, {@code BUSY}, {@code
 *       DOWN}) from the transition into the first to the transition to {@code UP} or {@code WARN};
 *       a period that holds {@code STALE} or {@code DOWN} and lasts at least {@code outage-min} (10
 *       s by default) is an outage from its start, reason {@code detail.reason} of its first {@code
 *       STALE} or {@code DOWN} when it is one of {@value #SESSION_LOST}, {@value #SERVER_DOWN},
 *       {@value #QUEUE_OVERFLOW}, otherwise {@value #SESSION_LOST}; a shorter one is nothing (the
 *       agent queue resends, no data is lost); a period of {@code BUSY} only is a pause ({@code
 *       cause} of the {@code BUSY} transition, {@code max_pause_ms} of the recovery);
 *   <li>a transition to {@code DOWN} with reason {@value #AGENT_BYE} (the 5 minute grace after an
 *       {@code AgentBye} ended) is a planned stop: it starts no period (ADR-0010 C-214: no shading
 *       after every deploy or restart; the instance stays {@code DOWN});
 *   <li>a server {@code stop} event ({@code app_id} and {@code instance_id} null) starts a {@value
 *       #SERVER_DOWN} outage of every application, the next {@code start} ends it.
 * </ul>
 *
 * The last event before the range tells whether a period was already going on at its start (its
 * time is the period start). Spans are clipped to the range; one that has not ended by the end of
 * the range ends there, or has no end ({@code to} null) when the range reaches the present (it is
 * still going on); its length so far decides whether an open period is an outage yet.
 */
public final class Outages {

  /** The agent session was lost (no heartbeat, stream ended). */
  public static final String SESSION_LOST = "session_lost";

  /** The Argos server was down. */
  public static final String SERVER_DOWN = "server_down";

  /** The agent dropped data (queue overflow). Reserved: no producer in Phase 1 (ADR-0010 C-214). */
  public static final String QUEUE_OVERFLOW = "queue_overflow";

  /**
   * The state reason of a planned stop ({@code DOWN} after the {@code AgentBye} grace): not an
   * outage (ADR-0010 C-214).
   */
  public static final String AGENT_BYE = "agent_bye";

  /** The default {@code argos.collector.outage-min} (ADR-0011 C-321). */
  public static final Duration DEFAULT_OUTAGE_MIN = Duration.ofSeconds(10);

  private static final Set<String> REASONS = Set.of(SESSION_LOST, SERVER_DOWN, QUEUE_OVERFLOW);
  private static final Set<String> LOST_STATES = Set.of("STALE", "DOWN");
  private static final String BUSY = "BUSY";
  private static final Set<String> UP_STATES = Set.of("UP", "WARN");

  /** Sort key of server events (no instance). */
  private static final int SERVER = -1;

  private Outages() {}

  /**
   * One outage.
   *
   * @param from start (clipped to the range)
   * @param to end (clipped to the range), null while it lasts
   * @param reason {@code server_down}, {@code session_lost} or {@code queue_overflow}
   * @param instanceId the instance, null for a server outage
   */
  public record Outage(Instant from, Instant to, String reason, Integer instanceId) {}

  /**
   * One pause: an instance was BUSY (alive, paused by GC, a stall or a command) and never lost
   * (ADR-0011 C-321).
   *
   * @param instanceId the instance
   * @param from start (clipped to the range)
   * @param to end (clipped to the range), null while it lasts
   * @param cause {@code gc_pressure}, {@code stall} or {@code command}
   * @param maxPauseMs the longest pause or stall the recovering heartbeat reported, null without
   */
  public record Pause(
      Integer instanceId, Instant from, Instant to, String cause, Long maxPauseMs) {}

  /** The outages and pauses of one range. */
  public record Spans(List<Outage> outages, List<Pause> pauses) {}

  /**
   * The outages of {@code [from, to)} with the default {@code outage-min}.
   *
   * @param events the state events of the range and the last one before it (any order)
   * @param instances the instances to report (every instance when empty); server outages always
   * @param now the present: an outage still going on at the end of a range that reaches it has no
   *     end
   */
  public static List<Outage> derive(
      List<StateEventRecord> events,
      Instant from,
      Instant to,
      Set<Integer> instances,
      Instant now) {
    return spans(events, from, to, instances, now, DEFAULT_OUTAGE_MIN).outages();
  }

  /**
   * The outages and pauses of {@code [from, to)} (the class comment).
   *
   * @param events the state events of the range and the last one before it (any order)
   * @param instances the instances to report (every instance when empty); server outages always
   * @param now the present: a span still going on at the end of a range that reaches it has no end
   * @param outageMin shorter periods with {@code STALE} or {@code DOWN} are no outage
   */
  public static Spans spans(
      List<StateEventRecord> events,
      Instant from,
      Instant to,
      Set<Integer> instances,
      Instant now,
      Duration outageMin) {
    Map<Integer, List<StateEventRecord>> byKey = new TreeMap<>();
    for (StateEventRecord e : events) {
      int key = e.instanceId() == null ? SERVER : e.instanceId();
      if (key != SERVER && !instances.isEmpty() && !instances.contains(key)) {
        continue;
      }
      if (key == SERVER && !(e.type().equals("start") || e.type().equals("stop"))) {
        continue;
      }
      if (key != SERVER && !e.type().equals("state")) {
        continue;
      }
      byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
    }
    boolean live = !to.isBefore(now);
    Instant end = live ? now : to;
    List<Outage> out = new ArrayList<>();
    List<Pause> pauses = new ArrayList<>();
    for (Map.Entry<Integer, List<StateEventRecord>> entry : byKey.entrySet()) {
      int key = entry.getKey();
      List<StateEventRecord> list = new ArrayList<>(entry.getValue());
      list.sort(Comparator.comparing(StateEventRecord::ts));
      if (key == SERVER) {
        serverOutages(list, from, to, live, out);
        continue;
      }
      Period p = null;
      for (StateEventRecord e : list) {
        String state = e.toState() == null ? "" : e.toState().toUpperCase(Locale.ROOT);
        if (UP_STATES.contains(state)) {
          if (p != null) {
            p.close(e.ts(), e.maxPauseMs(), key, from, to, outageMin, out, pauses);
            p = null;
          }
        } else if (LOST_STATES.contains(state)
            && !AGENT_BYE.equalsIgnoreCase(Objects.requireNonNullElse(e.reason(), ""))) {
          if (p == null) {
            p = new Period(e.ts());
          }
          if (!p.lost) {
            p.lost = true;
            p.reason = reason(e.reason());
          }
        } else if (BUSY.equals(state) && p == null) {
          p = new Period(e.ts());
          p.cause = e.cause();
        }
      }
      if (p != null) {
        p.open(end, live, key, from, to, outageMin, out, pauses);
      }
    }
    out.sort(
        Comparator.comparing(Outage::from)
            .thenComparingInt(o -> o.instanceId() == null ? SERVER : o.instanceId()));
    pauses.sort(Comparator.comparing(Pause::from).thenComparing(Pause::instanceId));
    return new Spans(List.copyOf(out), List.copyOf(pauses));
  }

  private static void serverOutages(
      List<StateEventRecord> list, Instant from, Instant to, boolean live, List<Outage> out) {
    Instant start = null;
    for (StateEventRecord e : list) {
      if (e.type().equals("stop")) {
        if (start == null) {
          start = e.ts();
        }
      } else if (e.type().equals("start") && start != null) {
        Instant a = start.isBefore(from) ? from : start;
        Instant b = e.ts().isAfter(to) ? to : e.ts();
        if (a.isBefore(b)) {
          out.add(new Outage(a, b, SERVER_DOWN, null));
        }
        start = null;
      }
    }
    if (start != null) {
      Instant clippedFrom = start.isBefore(from) ? from : start;
      if (clippedFrom.isBefore(to)) {
        out.add(new Outage(clippedFrom, live ? null : to, SERVER_DOWN, null));
      }
    }
  }

  private static String reason(String stored) {
    String r = Objects.requireNonNullElse(stored, "").toLowerCase(Locale.ROOT);
    return REASONS.contains(r) ? r : SESSION_LOST;
  }

  /** An abnormal period of one instance being read. */
  private static final class Period {
    final Instant start;
    boolean lost;
    String reason;
    String cause;

    Period(Instant start) {
      this.start = start;
    }

    /** The period ended at {@code end} (a transition to UP or WARN). */
    void close(
        Instant end,
        Long maxPauseMs,
        int key,
        Instant from,
        Instant to,
        Duration outageMin,
        List<Outage> out,
        List<Pause> pauses) {
      Instant a = start.isBefore(from) ? from : start;
      Instant b = end.isAfter(to) ? to : end;
      if (!a.isBefore(b)) {
        return;
      }
      if (lost) {
        if (Duration.between(start, end).compareTo(outageMin) >= 0) {
          out.add(new Outage(a, b, reason, key));
        }
      } else {
        pauses.add(new Pause(key, a, b, cause, maxPauseMs));
      }
    }

    /** The period goes on at {@code end} (the present, or the range end). */
    void open(
        Instant end,
        boolean live,
        int key,
        Instant from,
        Instant to,
        Duration outageMin,
        List<Outage> out,
        List<Pause> pauses) {
      Instant a = start.isBefore(from) ? from : start;
      if (!a.isBefore(to)) {
        return;
      }
      Instant b = live ? null : to;
      if (lost) {
        if (Duration.between(start, end).compareTo(outageMin) >= 0) {
          out.add(new Outage(a, b, reason, key));
        }
      } else {
        pauses.add(new Pause(key, a, b, cause, null));
      }
    }
  }
}
