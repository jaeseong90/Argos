/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The profiling session in force on this agent (F-A18, ADR-0010 C-279 (6)): temporary custom method
 * items with a deadline. A session is not configuration: its items never join the remote overlay or
 * the configuration hash, a {@code ServerHello.config} or a {@code CONFIG_RELOAD} leaves it alone,
 * and only its own push (start, stop) or its deadline changes it. The {@link ConfigPushApplier}
 * changes it on {@code argos-command}; the dispatcher reads the deadline there too (its timed
 * wait), so the revert happens without the server. The deadline and the active flag are volatile
 * for the self-diagnostics reader.
 */
final class ProfilingSession {
  /** Self-diagnostics extras keys. */
  static final String EXTRA_ACTIVE = "profiling_active";

  static final String EXTRA_ITEMS = "profiling_items";
  static final String EXTRA_REMAINING = "profiling_remaining_seconds";
  static final String EXTRA_ENDED = "profiling_sessions_ended";

  private volatile boolean active;
  private volatile long deadlineNanos;
  private volatile List<String> items = Collections.emptyList();
  private volatile String id = "";
  private final AtomicLong ended = new AtomicLong();

  /** True while a session is in force. */
  boolean active() {
    return active;
  }

  /** The {@code System.nanoTime()} at which the session ends (meaningful while active). */
  long deadlineNanos() {
    return deadlineNanos;
  }

  /** The session's items (empty without a session). */
  List<String> items() {
    return items;
  }

  /** The session id: the {@code change_id} of the push that started it (empty without one). */
  String id() {
    return id;
  }

  void start(String sessionId, List<String> sessionItems, long deadline) {
    this.items = Collections.unmodifiableList(new ArrayList<String>(sessionItems));
    this.id = sessionId == null ? "" : sessionId;
    this.deadlineNanos = deadline;
    this.active = true;
  }

  void clear() {
    if (active) {
      ended.incrementAndGet();
    }
    this.active = false;
    this.items = Collections.emptyList();
    this.id = "";
    this.deadlineNanos = 0L;
  }

  /** True when a session is in force and its deadline is reached at {@code nowNanos}. */
  boolean due(long nowNanos) {
    return active && nowNanos - deadlineNanos >= 0;
  }

  /** Whole seconds left at {@code nowNanos} (0 without a session or past the deadline). */
  long remainingSeconds(long nowNanos) {
    if (!active) {
      return 0;
    }
    long left = deadlineNanos - nowNanos;
    return left <= 0 ? 0 : (left + TimeUnit.SECONDS.toNanos(1) - 1) / TimeUnit.SECONDS.toNanos(1);
  }

  /** The self-diagnostics values (no item text: counts and seconds only). */
  Map<String, Object> diagnostics(long nowNanos) {
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    out.put(EXTRA_ACTIVE, Boolean.valueOf(active));
    out.put(EXTRA_ITEMS, Long.valueOf(items.size()));
    out.put(EXTRA_REMAINING, Long.valueOf(remainingSeconds(nowNanos)));
    out.put(EXTRA_ENDED, Long.valueOf(ended.get()));
    return out;
  }
}
