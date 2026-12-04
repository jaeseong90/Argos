/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.crash;

import io.argos.agent.core.command.EnvMasker;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.log.AgentLogger;
import io.argos.agent.core.transport.AgentSession;
import io.argos.proto.v1.CrashReport;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The crash log report of one agent start (ADR-0010 C-282 (2), 10 §12.3), run from the {@code
 * argos-metrics} tick (an agent thread, never premain or an application thread):
 *
 * <ol>
 *   <li>{@value #DELAY_MS} ms after the agent started, with {@code diagnostics.crash-log.enabled}
 *       (read from the configuration in force; while it is off the task waits, so a remote change
 *       to on runs it later), one {@link CrashLogScanner#scan} prepares at most {@value
 *       CrashLogScanner#MAX_FILES} reports;
 *   <li>they are sent on the session stream ({@link AgentSession#crashReport}) as soon as a session
 *       is established, each once; the server deduplicates a file it already has;
 *   <li>reports that find no session within {@value #SEND_WINDOW_MS} ms, or that the setting turns
 *       off before they leave, are dropped (they are reported again by the next agent start).
 * </ol>
 *
 * Not thread-safe: the metrics thread only. Never throws.
 */
public final class CrashLogTask {
  /** The delay after the agent start before the scan. */
  public static final long DELAY_MS = 60_000L;

  /** How long prepared reports wait for a session. */
  static final long SEND_WINDOW_MS = 30L * 60 * 1000;

  /** The reports' way out (the session; tests). */
  interface Sink {
    /** True when {@code report} was handed to an established session. */
    boolean send(CrashReport report);
  }

  /** The scan of this JVM (tests replace it). */
  interface ScannerFactory {
    /** The reports of the files to report at {@code nowMs}. */
    List<CrashReport> scan(AgentConfig config, long nowMs);
  }

  private final long startMs;
  private final Sink sink;
  private final ScannerFactory scanners;
  private boolean scanned;
  private long scannedAtMs;
  private List<CrashReport> pending = Collections.<CrashReport>emptyList();
  private int sent;

  /** The task of an agent started at {@code startMs} that sends through the agent session. */
  public static CrashLogTask create(long startMs) {
    return new CrashLogTask(
        startMs,
        new Sink() {
          @Override
          public boolean send(CrashReport report) {
            AgentSession session = AgentSession.current();
            return session != null && session.crashReport(report);
          }
        },
        new ScannerFactory() {
          @Override
          public List<CrashReport> scan(AgentConfig config, long nowMs) {
            return scannerOf(config).scan(nowMs);
          }
        });
  }

  CrashLogTask(long startMs, Sink sink, ScannerFactory scanners) {
    this.startMs = startMs;
    this.sink = sink;
    this.scanners = scanners;
  }

  /** One tick at wall-clock {@code nowMs} with the configuration in force. */
  public void tick(long nowMs, AgentConfig config) {
    try {
      boolean enabled = config == null || config.crashLogEnabled();
      if (!scanned) {
        if (!enabled || nowMs - startMs < DELAY_MS) {
          return;
        }
        scanned = true;
        scannedAtMs = nowMs;
        List<CrashReport> found = scanners.scan(config, nowMs);
        pending = found == null ? Collections.<CrashReport>emptyList() : found;
        if (!pending.isEmpty()) {
          AgentLogger.info(
              "found {} JVM crash log(s) of earlier processes to report", pending.size());
        }
      }
      if (pending.isEmpty()) {
        return;
      }
      if (!enabled || nowMs - scannedAtMs > SEND_WINDOW_MS) {
        pending = Collections.<CrashReport>emptyList();
        return;
      }
      List<CrashReport> left = new ArrayList<CrashReport>();
      for (CrashReport report : pending) {
        if (sink.send(report)) {
          sent++;
        } else {
          left.add(report);
        }
      }
      pending = left;
    } catch (Throwable t) {
      pending = Collections.<CrashReport>emptyList();
    }
  }

  /** Reports handed to a session so far (tests). */
  int sent() {
    return sent;
  }

  /** Reports waiting for a session (tests). */
  int pending() {
    return pending.size();
  }

  /** The scanner of this JVM: {@code -XX:ErrorFile}, {@code user.dir}, the tmpdir, the paths. */
  static CrashLogScanner scannerOf(AgentConfig config) {
    String errorFile = null;
    long pid = -1;
    try {
      RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
      for (String argument : runtime.getInputArguments()) {
        if (argument != null && argument.startsWith("-XX:ErrorFile=")) {
          errorFile = argument.substring("-XX:ErrorFile=".length());
        }
      }
      pid = currentPid(runtime.getName());
    } catch (RuntimeException ignored) {
      // Without the runtime bean: no ErrorFile, no own pid.
    }
    List<String> paths = config == null ? Collections.<String>emptyList() : config.crashLogPaths();
    EnvMasker masker;
    try {
      masker = config == null ? EnvMasker.builtIn() : new EnvMasker(config.envDumpMaskPatterns());
    } catch (RuntimeException e) {
      masker = EnvMasker.builtIn();
    }
    return CrashLogScanner.of(
        errorFile,
        System.getProperty("user.dir"),
        System.getProperty("java.io.tmpdir"),
        paths,
        pid,
        new HsErrFilter(masker));
  }

  /** The pid of a {@code RuntimeMXBean} name {@code pid@host}, or -1. */
  static long currentPid(String runtimeName) {
    if (runtimeName == null) {
      return -1;
    }
    int at = runtimeName.indexOf('@');
    try {
      return Long.parseLong(at < 0 ? runtimeName : runtimeName.substring(0, at));
    } catch (NumberFormatException e) {
      return -1;
    }
  }
}
