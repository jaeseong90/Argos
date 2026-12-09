/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What one activity snapshot says (docs/21 section 3.4, ADR-0011 C-306): the blocking relations
 * (how many sessions each one blocks directly, and the root blockers: sessions that block others
 * and wait for no session of the snapshot; in a wait cycle the smallest session id), the elapsed
 * times, the order in which sessions are kept when a snapshot has more than {@link #MAX_SESSIONS},
 * and the derived values of the {@code db_*} metrics:
 *
 * <ul>
 *   <li>{@code db_active_sessions{wait_group}}: active client sessions per wait group (an active
 *       session without a wait is on CPU); the average over time is the database load;
 *   <li>{@code db_blocked_sessions}: sessions waiting for another session's lock;
 *   <li>{@code db_blocking_duration_max_seconds}: the longest current wait of a blocked session;
 *   <li>{@code db_longest_query_seconds}: the longest running statement of an active client
 *       session;
 *   <li>{@code db_idle_in_transaction_max_seconds}: the longest idle time of a session with an open
 *       transaction.
 * </ul>
 *
 * Background processes of the engine count in none of these.
 */
final class ActivityAnalysis {

  /** Session rows kept per snapshot (the rest is counted in the marker row only). */
  static final int MAX_SESSIONS = 1_000;

  /** One analysed session. */
  record Session(
      SessionSample sample,
      long statementElapsedMs,
      long transactionElapsedMs,
      long stateElapsedMs,
      int blockingCount,
      boolean rootBlocker) {

    boolean blocked() {
      return !sample.blockedBy().isEmpty();
    }
  }

  /**
   * The analysis.
   *
   * @param sessions the sessions to keep, most important first (at most {@link #MAX_SESSIONS})
   * @param total sessions in the snapshot
   * @param active active client sessions
   * @param blocked blocked sessions
   * @param idleInTransaction sessions idle in a transaction
   * @param activeByGroup active client sessions per wait group (every group present)
   * @param blockingMaxSeconds the longest wait of a blocked session (0 when none)
   * @param longestQuerySeconds the longest running statement (0 when none)
   * @param idleInTransactionMaxSeconds the longest idle-in-transaction time (0 when none)
   * @param cut whether sessions were left out
   */
  record Result(
      List<Session> sessions,
      int total,
      int active,
      int blocked,
      int idleInTransaction,
      Map<WaitGroup, Integer> activeByGroup,
      double blockingMaxSeconds,
      double longestQuerySeconds,
      double idleInTransactionMaxSeconds,
      boolean cut) {}

  private ActivityAnalysis() {}

  static Result analyse(Instant at, List<SessionSample> samples) {
    Map<String, SessionSample> byId = new HashMap<>();
    for (SessionSample s : samples) {
      byId.putIfAbsent(s.sessionId(), s);
    }
    Map<String, Integer> blocking = new HashMap<>();
    for (SessionSample s : byId.values()) {
      for (String b : new HashSet<>(s.blockedBy())) {
        if (!b.equals(s.sessionId())) {
          blocking.merge(b, 1, Integer::sum);
        }
      }
    }
    Set<String> roots = roots(byId, blocking);
    Map<WaitGroup, Integer> byGroup = new EnumMap<>(WaitGroup.class);
    for (WaitGroup g : WaitGroup.values()) {
      byGroup.put(g, 0);
    }
    List<Session> sessions = new ArrayList<>();
    int active = 0;
    int blocked = 0;
    int idleInTx = 0;
    long blockingMax = 0;
    long longest = 0;
    long idleMax = 0;
    for (SessionSample s : byId.values()) {
      long statement = elapsed(at, s.statementStart());
      long transaction = elapsed(at, s.transactionStart());
      long state = elapsed(at, s.stateSince());
      boolean isBlocked = !s.blockedBy().isEmpty();
      if (isBlocked) {
        blocked++;
        long wait = state >= 0 ? state : statement;
        blockingMax = Math.max(blockingMax, Math.max(0, wait));
      }
      if (!s.background()) {
        if (s.state() == SessionState.ACTIVE) {
          active++;
          WaitGroup g = s.waitGroup() == null ? WaitGroup.CPU : s.waitGroup();
          byGroup.merge(g, 1, Integer::sum);
          longest = Math.max(longest, Math.max(0, statement));
        } else if (s.state() == SessionState.IDLE_IN_TRANSACTION) {
          idleInTx++;
          long idle = state >= 0 ? state : transaction;
          idleMax = Math.max(idleMax, Math.max(0, idle));
        }
      }
      sessions.add(
          new Session(
              s,
              statement,
              transaction,
              state,
              blocking.getOrDefault(s.sessionId(), 0),
              roots.contains(s.sessionId())));
    }
    sessions.sort(
        Comparator.comparingInt(ActivityAnalysis::rank)
            .thenComparing(Comparator.comparingLong(Session::statementElapsedMs).reversed())
            .thenComparing(x -> x.sample().sessionId()));
    boolean cut = sessions.size() > MAX_SESSIONS;
    List<Session> kept = cut ? List.copyOf(sessions.subList(0, MAX_SESSIONS)) : sessions;
    return new Result(
        kept,
        byId.size(),
        active,
        blocked,
        idleInTx,
        byGroup,
        blockingMax / 1000.0,
        longest / 1000.0,
        idleMax / 1000.0,
        cut);
  }

  /** Blockers and blocked first, then active, idle in transaction, the rest. */
  private static int rank(Session s) {
    if (s.rootBlocker()) {
      return 0;
    }
    if (s.blockingCount() > 0 || s.blocked()) {
      return 1;
    }
    return switch (s.sample().state()) {
      case ACTIVE -> s.sample().background() ? 4 : 2;
      case IDLE_IN_TRANSACTION -> 3;
      default -> 5;
    };
  }

  /**
   * The root blockers: sessions that block others and wait for no session of the snapshot; for a
   * wait cycle among blocked sessions, the smallest session id of the cycle.
   */
  static Set<String> roots(Map<String, SessionSample> byId, Map<String, Integer> blocking) {
    Set<String> roots = new HashSet<>();
    for (Map.Entry<String, Integer> e : blocking.entrySet()) {
      SessionSample s = byId.get(e.getKey());
      if (s == null) {
        continue;
      }
      boolean waits = false;
      for (String b : s.blockedBy()) {
        if (byId.containsKey(b) && !b.equals(s.sessionId())) {
          waits = true;
          break;
        }
      }
      if (!waits) {
        roots.add(s.sessionId());
      }
    }
    // Cycles: follow the first present blocker from every blocked session.
    Set<String> done = new HashSet<>();
    for (SessionSample s : byId.values()) {
      if (s.blockedBy().isEmpty() || done.contains(s.sessionId())) {
        continue;
      }
      List<String> path = new ArrayList<>();
      Set<String> onPath = new HashSet<>();
      String current = s.sessionId();
      while (current != null && !done.contains(current) && onPath.add(current)) {
        path.add(current);
        if (roots.contains(current)) {
          break;
        }
        current = firstPresentBlocker(byId.get(current), byId);
      }
      if (current != null && onPath.contains(current) && !roots.contains(current)) {
        // A cycle from current to the end of the path.
        int from = path.indexOf(current);
        String min = null;
        for (String id : path.subList(from, path.size())) {
          if (min == null || id.compareTo(min) < 0) {
            min = id;
          }
        }
        roots.add(min);
      }
      done.addAll(path);
    }
    return roots;
  }

  private static @Nullable String firstPresentBlocker(
      @Nullable SessionSample s, Map<String, SessionSample> byId) {
    if (s == null) {
      return null;
    }
    for (String b : s.blockedBy()) {
      if (byId.containsKey(b) && !b.equals(s.sessionId())) {
        return b;
      }
    }
    return null;
  }

  /** Milliseconds from {@code since} to {@code at}, -1 when unknown (never negative otherwise). */
  static long elapsed(Instant at, @Nullable Instant since) {
    if (since == null) {
      return -1;
    }
    long ms = Duration.between(since, at).toMillis();
    return Math.max(0, ms);
  }
}
