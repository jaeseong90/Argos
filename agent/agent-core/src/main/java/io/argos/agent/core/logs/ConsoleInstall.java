/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

import io.argos.agent.core.boot.AgentStarter;
import io.argos.agent.core.guard.RetransformLimiter;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * When the {@code console} module (standard output capture, ADR-0010 C-280 (11)) is installed: at
 * agent start only when {@code logs.enabled} and {@code logs.capture-stdout} are both on there, so
 * that the default configuration adds nothing to premain (no {@code java.io.PrintStream}
 * retransformation, no module class loaded; N-30). Otherwise the first remote change that turns
 * both keys on installs the module ({@link AgentStarter#installConsole()}) by retransforming {@code
 * java.io.PrintStream} once, counted by the retransform limiter of custom methods (one class,
 * {@code retransform_limit} when refused). Turning the keys off again needs no retransformation:
 * the advice's gate reads them and returns at once.
 */
public final class ConsoleInstall {
  /** The service entry of the module (agent start skips it unless both keys are on). */
  public static final String MODULE_CLASS = "io.argos.agent.instrumentation.console.ConsoleModule";

  private static final AtomicBoolean INSTALLED = new AtomicBoolean();
  private static final AtomicBoolean INSTALLING = new AtomicBoolean();

  private ConsoleInstall() {}

  /** The agent start installed the module. */
  public static void installedAtStart() {
    INSTALLED.set(true);
  }

  /** Whether the module is installed (at start or later). */
  public static boolean installed() {
    return INSTALLED.get();
  }

  /**
   * Installs the module unless it is installed already: null when it is installed now (or there is
   * nothing to install: no agent start, as in unit tests, or the module is off by {@code
   * instrumentation.disabled}), else the refusal ({@code retransform_limit} of {@code limiter},
   * which may be null, or a failed installation).
   */
  public static String install(RetransformLimiter limiter) {
    if (INSTALLED.get() || !AgentStarter.consoleInstallable()) {
      return null;
    }
    if (limiter != null) {
      RetransformLimiter.Decision decision = limiter.tryAcquire(1);
      if (!decision.allowed()) {
        return RetransformLimiter.REASON
            + ": java.io.PrintStream for logs.capture-stdout ("
            + decision.name().toLowerCase(java.util.Locale.ROOT)
            + ")";
      }
    }
    // Configuration pushes are applied one at a time; the flag only guards against a second caller.
    if (!INSTALLING.compareAndSet(false, true)) {
      return INSTALLED.get() ? null : "console capture is being installed";
    }
    try {
      if (INSTALLED.get()) {
        return null;
      }
      if (!AgentStarter.installConsole()) {
        return "console capture could not be installed (see the agent log)";
      }
      INSTALLED.set(true);
      return null;
    } finally {
      INSTALLING.set(false);
    }
  }
}
