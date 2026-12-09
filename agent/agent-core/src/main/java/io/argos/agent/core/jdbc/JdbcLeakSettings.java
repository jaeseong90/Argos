/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import io.argos.agent.core.config.AgentConfig;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The {@code jdbc.*} settings of 10 §20.4 (ADR-0011 C-312) as one immutable value: the tracker
 * reads one volatile reference per decision, and a remote change replaces the whole value ({@code
 * RuntimeApplier}, no retransformation).
 */
public final class JdbcLeakSettings {
  /** {@code jdbc.leak.capture-stack=off}. */
  public static final int STACK_OFF = 0;

  /** {@code jdbc.leak.capture-stack=on-leak} (default). */
  public static final int STACK_ON_LEAK = 1;

  /** {@code jdbc.leak.capture-stack=sampled}. */
  public static final int STACK_SAMPLED = 2;

  /** The 10 §20.4 defaults. */
  public static final JdbcLeakSettings DEFAULTS =
      new JdbcLeakSettings(
          true, 60_000, STACK_ON_LEAK, true, Collections.<String>emptyList(), 60, 10_000);

  final boolean enabled;
  final long heldThresholdNanos;
  final int heldThresholdMs;
  final int captureStack;
  final boolean commitMissing;
  final Set<String> ignorePools;
  final int profilePerMinute;
  final long fetchExcessRows;

  public JdbcLeakSettings(
      boolean enabled,
      int heldThresholdMs,
      int captureStack,
      boolean commitMissing,
      List<String> ignorePools,
      int profilePerMinute,
      long fetchExcessRows) {
    this.enabled = enabled;
    this.heldThresholdMs = Math.max(1, heldThresholdMs);
    this.heldThresholdNanos = this.heldThresholdMs * 1_000_000L;
    this.captureStack =
        captureStack == STACK_OFF || captureStack == STACK_SAMPLED ? captureStack : STACK_ON_LEAK;
    this.commitMissing = commitMissing;
    Set<String> pools = new LinkedHashSet<String>();
    if (ignorePools != null) {
      for (String pool : ignorePools) {
        if (pool != null && !pool.trim().isEmpty() && pools.size() < 32) {
          pools.add(pool.trim());
        }
      }
    }
    this.ignorePools = Collections.unmodifiableSet(pools);
    this.profilePerMinute = Math.max(0, profilePerMinute);
    this.fetchExcessRows = Math.max(1L, fetchExcessRows);
  }

  /** The settings of {@code config} (the {@code jdbc.*} keys). */
  public static JdbcLeakSettings of(AgentConfig config) {
    return new JdbcLeakSettings(
        config.jdbcLeakEnabled(),
        config.jdbcLeakHeldThresholdMs(),
        captureStack(config.jdbcLeakCaptureStack()),
        config.jdbcLeakCommitMissingEnabled(),
        config.jdbcLeakCommitMissingIgnorePools(),
        config.jdbcLeakProfilePerMinute(),
        config.jdbcFetchExcessRows());
  }

  /** {@code off}, {@code on-leak} or {@code sampled} as a {@code STACK_*} constant. */
  static int captureStack(String value) {
    String mode = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    if (mode.equals("off")) {
      return STACK_OFF;
    }
    if (mode.equals("sampled")) {
      return STACK_SAMPLED;
    }
    return STACK_ON_LEAK;
  }

  public boolean enabled() {
    return enabled;
  }

  public int heldThresholdMs() {
    return heldThresholdMs;
  }

  public int captureStack() {
    return captureStack;
  }

  public boolean commitMissing() {
    return commitMissing;
  }

  public Set<String> ignorePools() {
    return ignorePools;
  }

  public int profilePerMinute() {
    return profilePerMinute;
  }

  public long fetchExcessRows() {
    return fetchExcessRows;
  }
}
