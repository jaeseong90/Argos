/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.capture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * The pure rules of the evidence capture (ADR-0010 C-285 (6)): which instances an alert captures
 * ({@link #pick}) and the server-wide budget ({@link Budget}).
 */
public final class CapturePlan {

  /** Instances an application rule captures at most. */
  public static final int MAX_INSTANCES = 3;

  /** Commands the server issues for captures per {@link #BUDGET_WINDOW_MS} at most. */
  public static final int SERVER_CAP = 20;

  /** The window of the server-wide cap (10 minutes). */
  public static final long BUDGET_WINDOW_MS = 600_000L;

  private CapturePlan() {}

  /**
   * One live instance of the application.
   *
   * @param instanceId the instance
   * @param name its name
   * @param active the active transactions of its latest fresh snapshot, -1 when it has none
   */
  public record Candidate(int instanceId, String name, int active) {}

  /**
   * The instances to capture: the unit's own instance when the alert is about one (if it is live),
   * else up to {@link #MAX_INSTANCES} live instances with the most active transactions (ties by
   * instance id; instances without a fresh snapshot last).
   *
   * @param instanceId the alert unit's instance, or null for an application, service or host unit
   */
  public static List<Candidate> pick(List<Candidate> live, Integer instanceId) {
    if (instanceId != null) {
      for (Candidate c : live) {
        if (c.instanceId() == instanceId) {
          return List.of(c);
        }
      }
      return List.of();
    }
    List<Candidate> sorted = new ArrayList<>(live);
    sorted.sort(
        Comparator.comparingInt(Candidate::active)
            .reversed()
            .thenComparingInt(Candidate::instanceId));
    return List.copyOf(sorted.subList(0, Math.min(MAX_INSTANCES, sorted.size())));
  }

  /**
   * The server-wide capture budget: at most {@link #SERVER_CAP} commands per {@link
   * #BUDGET_WINDOW_MS} (a burst of alerts must not flood the agents). Not thread-safe.
   */
  public static final class Budget {
    private final int cap;
    private final long windowMs;
    private final Deque<Long> issued = new ArrayDeque<>();

    /** The default budget. */
    public Budget() {
      this(SERVER_CAP, BUDGET_WINDOW_MS);
    }

    /** A budget of {@code cap} per {@code windowMs}. */
    public Budget(int cap, long windowMs) {
      this.cap = cap;
      this.windowMs = windowMs;
    }

    /** Takes one slot at {@code nowMs}; false when the budget is used up. */
    public boolean take(long nowMs) {
      while (!issued.isEmpty() && nowMs - issued.peekFirst() >= windowMs) {
        issued.pollFirst();
      }
      if (issued.size() >= cap) {
        return false;
      }
      issued.addLast(nowMs);
      return true;
    }

    /** Gives back the slot of a command that was refused after all. */
    public void giveBack() {
      issued.pollLast();
    }

    /** Slots in use at {@code nowMs}. */
    public int used(long nowMs) {
      while (!issued.isEmpty() && nowMs - issued.peekFirst() >= windowMs) {
        issued.pollFirst();
      }
      return issued.size();
    }
  }
}
