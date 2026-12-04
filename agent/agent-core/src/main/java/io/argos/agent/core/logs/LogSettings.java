/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

import io.argos.agent.bootstrap.CaptureConfig;
import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.masking.LogMasker;
import io.argos.proto.ProtocolLimits;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The {@code logs.*} keys in force (ADR-0010 C-280, 10 §15), immutable: published as one volatile
 * value by {@link LogCollector#settings(LogSettings)} at start and on every remote change of a
 * {@code logs.*} key or {@code capture.remote-ip} (the IP mode of the masking).
 */
public final class LogSettings {
  /** Burst of the per-instance rate ({@code logs.max-per-second}): fixed by C-280 (2). */
  public static final int BURST = 1_000;

  /** Collection off (the default of {@code logs.enabled}). */
  public static final LogSettings OFF =
      new LogSettings(
          false, LogLevel.WARN, new String[0], 200, new String[0], LogMasker.defaults(), false);

  private final boolean enabled;
  private final int level;
  private final String[] excludePrefixes;
  private final int maxPerSecond;
  private final String[] mdcKeys;
  private final LogMasker masker;
  private final boolean captureStdout;

  LogSettings(
      boolean enabled,
      int level,
      String[] excludePrefixes,
      int maxPerSecond,
      String[] mdcKeys,
      LogMasker masker,
      boolean captureStdout) {
    this.enabled = enabled;
    this.level = level;
    this.excludePrefixes = excludePrefixes;
    this.maxPerSecond = Math.max(1, maxPerSecond);
    this.mdcKeys = mdcKeys;
    this.masker = masker;
    this.captureStdout = captureStdout;
  }

  /** The settings of {@code config}. */
  public static LogSettings of(AgentConfig config) {
    return new LogSettings(
        config.logsEnabled(),
        level(config.logsLevel()),
        nonBlank(config.logsExcludeLoggers(), 64),
        config.logsMaxPerSecond(),
        nonBlank(config.logsMdcKeys(), ProtocolLimits.MAX_LOG_MDC),
        LogMasker.of(config.logsMaskKeys(), ipMode(config.captureRemoteIp())),
        config.logsCaptureStdout());
  }

  /** {@code logs.level} as a {@link LogLevel}; anything but ERROR and INFO is WARN. */
  static int level(String value) {
    String v = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    if ("ERROR".equals(v)) {
      return LogLevel.ERROR;
    }
    return "INFO".equals(v) ? LogLevel.INFO : LogLevel.WARN;
  }

  /** {@code capture.remote-ip} as a {@link CaptureConfig} {@code REMOTE_IP_*} mode. */
  static int ipMode(String value) {
    String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    if ("full".equals(v)) {
      return CaptureConfig.REMOTE_IP_FULL;
    }
    return "off".equals(v) ? CaptureConfig.REMOTE_IP_OFF : CaptureConfig.REMOTE_IP_MASKED;
  }

  private static String[] nonBlank(List<String> values, int max) {
    List<String> out = new ArrayList<String>();
    if (values != null) {
      for (String v : values) {
        if (v != null && !v.trim().isEmpty() && out.size() < max) {
          out.add(v.trim());
        }
      }
    }
    return out.toArray(new String[0]);
  }

  /** {@code logs.enabled}. */
  public boolean enabled() {
    return enabled;
  }

  /** The least severe collected {@link LogLevel}. */
  public int level() {
    return level;
  }

  /** {@code logs.max-per-second}. */
  public int maxPerSecond() {
    return maxPerSecond;
  }

  /** {@code logs.mdc-keys} (the array is shared: never change it). */
  String[] mdcKeys() {
    return mdcKeys;
  }

  /** The masking of this configuration. */
  public LogMasker masker() {
    return masker;
  }

  /** {@code logs.capture-stdout} (ADR-0010 C-280 (11)). */
  public boolean captureStdout() {
    return captureStdout;
  }

  /**
   * Whether console output of {@code level} ({@code System.out} INFO, {@code System.err} WARN) is
   * collected: enabled, {@code logs.capture-stdout}, at least as severe as {@code logs.level}, and
   * the logger names {@code System.out} / {@code System.err} not excluded.
   */
  boolean wantsConsole(int level) {
    return captureStdout
        && wants(level, level == LogLevel.INFO ? ConsoleCapture.STDOUT : ConsoleCapture.STDERR);
  }

  /**
   * Whether a line of {@code level} from {@code logger} is collected: enabled, at least as severe
   * as {@code logs.level}, no excluded prefix. No allocation.
   */
  boolean wants(int level, String logger) {
    if (!enabled || level < LogLevel.ERROR || level > this.level) {
      return false;
    }
    if (logger != null) {
      for (String prefix : excludePrefixes) {
        if (logger.startsWith(prefix)) {
          return false;
        }
      }
    }
    return true;
  }
}
