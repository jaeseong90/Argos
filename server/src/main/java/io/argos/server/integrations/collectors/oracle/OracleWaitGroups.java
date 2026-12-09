/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Oracle wait classes and events as the common wait groups (docs/21 section 3.1): a fixed table by
 * {@code WAIT_CLASS} with a few events moved where a DBA looks for them (redo writes and log
 * switches to {@link WaitGroup#COMMIT_LOG}, the resource manager's CPU queue to {@link
 * WaitGroup#CPU}). A session on CPU ({@code STATE} not {@code WAITING}) is {@link WaitGroup#CPU} by
 * its state, not by this table. The table is fixed by {@code OracleWaitGroupsTest}.
 */
public final class OracleWaitGroups {
  private OracleWaitGroups() {}

  /**
   * The wait group of a wait class and event (unknown and {@code Other}: {@link WaitGroup#OTHER}).
   */
  public static WaitGroup of(@Nullable String waitClass, @Nullable String event) {
    String e = event == null ? "" : event.toLowerCase(Locale.ROOT);
    if (e.startsWith("log file") || e.equals("log buffer space") || e.startsWith("lgwr")) {
      return WaitGroup.COMMIT_LOG;
    }
    if (e.startsWith("resmgr:cpu")) {
      return WaitGroup.CPU;
    }
    if (e.startsWith("enq: tx") || e.startsWith("enq: tm") || e.startsWith("enq: ul")) {
      return WaitGroup.LOCK;
    }
    if (waitClass == null) {
      return WaitGroup.OTHER;
    }
    return switch (waitClass) {
      case "User I/O", "System I/O" -> WaitGroup.IO;
      case "Commit" -> WaitGroup.COMMIT_LOG;
      case "Application", "Concurrency" -> WaitGroup.LOCK;
      case "Network" -> WaitGroup.NETWORK;
      case "Scheduler" -> WaitGroup.CPU;
      default -> WaitGroup.OTHER;
    };
  }

  /** Whether a wait class is idle (a session waiting for work, not for a resource). */
  public static boolean idle(@Nullable String waitClass) {
    return "Idle".equals(waitClass);
  }
}
