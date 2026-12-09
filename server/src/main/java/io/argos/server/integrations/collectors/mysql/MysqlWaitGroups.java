/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The fixed table from MySQL wait events ({@code
 * performance_schema.events_waits_current.EVENT_NAME}, Aurora MySQL's events included) to the wait
 * groups of docs/21 section 3.4 (unit tested, T-SV-221 in {@code MysqlCollectorUnitTest}). The same
 * principle as the PostgreSQL table: internal latches count as LOCK, except the ones of the commit
 * path.
 *
 * <table>
 *   <caption>Wait groups</caption>
 *   <tr><th>Group</th><th>EVENT_NAME</th></tr>
 *   <tr><td>CPU</td><td>no current wait (the thread's last wait has ended)</td></tr>
 *   <tr><td>COMMIT_LOG</td><td>redo log and binary log files ({@code
 *       wait/io/file/innodb/innodb_log_file}, {@code wait/io/file/sql/binlog}, {@code
 *       binlog_index}), commit-path latches ({@code wait/synch/.../MYSQL_BIN_LOG::*}, InnoDB {@code
 *       log_*} mutexes and events), Aurora {@code wait/io/aurora_redo_log_flush} and {@code
 *       wait/io/redo_log_flush}</td></tr>
 *   <tr><td>IO</td><td>every other {@code wait/io/file/*}, {@code wait/io/table/*} and Aurora
 *       {@code wait/io/aurora_*} storage event</td></tr>
 *   <tr><td>LOCK</td><td>{@code wait/lock/*} (table and metadata locks), every other {@code
 *       wait/synch/*} (mutexes, rw-locks, sx-locks, conditions), InnoDB row lock waits ({@link
 *       #ROW_LOCK_WAIT}, from {@code INNODB_TRX.trx_state})</td></tr>
 *   <tr><td>NETWORK</td><td>{@code wait/io/socket/*}, Aurora {@code
 *       wait/io/aurora_respond_to_client}</td></tr>
 *   <tr><td>OTHER</td><td>{@code SLEEP()} ({@code Item_func_sleep}, state "User sleep"), an active
 *       statement whose waits are not instrumented ({@link #NOT_INSTRUMENTED}), anything
 *       unknown</td></tr>
 * </table>
 */
public final class MysqlWaitGroups {
  private MysqlWaitGroups() {}

  /**
   * The wait event an Argos snapshot gives an InnoDB row lock wait: the Performance Schema has no
   * instrument for it; {@code INNODB_TRX.trx_state = 'LOCK WAIT'} tells it.
   */
  public static final String ROW_LOCK_WAIT = "innodb/row_lock_wait";

  /** The wait event of {@code SLEEP()} (thread state "User sleep"). */
  public static final String USER_SLEEP = "User sleep";

  /**
   * The wait event of an active statement while the {@code events_waits_current} consumer is off:
   * its wait cannot be told from CPU, so it counts as OTHER, never as CPU.
   */
  public static final String NOT_INSTRUMENTED = "waits_not_instrumented";

  private static final List<String> COMMIT_FILES =
      List.of(
          "wait/io/file/innodb/innodb_log_file",
          "wait/io/file/sql/binlog",
          "wait/io/file/sql/binlog_index",
          "wait/io/file/sql/binlog_cache",
          "wait/io/file/sql/binlog_index_cache");

  private static final List<String> COMMIT_SYNCH =
      List.of(
          "MYSQL_BIN_LOG::",
          "/log_sys",
          "/log_flush",
          "/log_write",
          "/log_writer",
          "/log_flusher",
          "/log_checkpointer",
          "/log_closer",
          "/log_limits",
          "/log_files",
          "/redo_log",
          "/commit_order_manager",
          "Commit_order_manager");

  /**
   * The group a thread state tells when no wait event does (the {@code events_waits_current}
   * consumer is off, or the wait is not instrumented): lock waits ({@code Waiting for table
   * metadata lock}, {@code Waiting for table level lock}, {@code Waiting for global read lock}),
   * {@code waiting for handler commit} and the commit-order waits, the client network states and
   * {@code User sleep}; null for any other state.
   */
  public static @Nullable WaitGroup ofState(@Nullable String state) {
    if (state == null || state.isBlank()) {
      return null;
    }
    String s = state.strip().toLowerCase(Locale.ROOT);
    if (s.equals("user sleep")) {
      return WaitGroup.OTHER;
    }
    if (s.startsWith("waiting for") && s.contains("lock")) {
      return WaitGroup.LOCK;
    }
    if (s.equals("waiting for handler commit")
        || s.startsWith("waiting for its turn to commit")
        || s.startsWith("waiting for preceding transaction to commit")
        || s.contains("binlog")) {
      return WaitGroup.COMMIT_LOG;
    }
    if (s.equals("sending to client")
        || s.equals("writing to net")
        || s.equals("reading from net")) {
      return WaitGroup.NETWORK;
    }
    return null;
  }

  /**
   * The group of an active thread's current wait.
   *
   * @param event the wait event name, or null when the thread waits for nothing (on CPU)
   */
  public static WaitGroup of(@Nullable String event) {
    if (event == null || event.isBlank()) {
      return WaitGroup.CPU;
    }
    String e = event.strip();
    if (e.equals(ROW_LOCK_WAIT)) {
      return WaitGroup.LOCK;
    }
    if (e.equals(USER_SLEEP) || e.equals(NOT_INSTRUMENTED) || e.contains("Item_func_sleep")) {
      return WaitGroup.OTHER;
    }
    if (e.startsWith("wait/io/socket/") || e.equals("wait/io/aurora_respond_to_client")) {
      return WaitGroup.NETWORK;
    }
    if (e.equals("wait/io/aurora_redo_log_flush") || e.equals("wait/io/redo_log_flush")) {
      return WaitGroup.COMMIT_LOG;
    }
    if (e.startsWith("wait/io/file/")) {
      return COMMIT_FILES.contains(e) ? WaitGroup.COMMIT_LOG : WaitGroup.IO;
    }
    if (e.startsWith("wait/io/table/") || e.startsWith("wait/io/aurora_")) {
      return WaitGroup.IO;
    }
    if (e.startsWith("wait/lock/")) {
      return WaitGroup.LOCK;
    }
    if (e.startsWith("wait/synch/")) {
      for (String c : COMMIT_SYNCH) {
        if (e.contains(c)) {
          return WaitGroup.COMMIT_LOG;
        }
      }
      return WaitGroup.LOCK;
    }
    return WaitGroup.OTHER;
  }
}
