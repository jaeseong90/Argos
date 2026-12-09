/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The fixed table from SQL Server wait types ({@code sys.dm_exec_requests.wait_type}, {@code
 * sys.dm_os_wait_stats.wait_type}) to the wait groups of docs/21 section 3.4 (unit tested, {@code
 * SqlServerWaitGroupsTest}). It follows the wait categories of Query Store ({@code
 * sys.query_store_wait_stats}) folded into the six groups; latches go to LOCK as the PostgreSQL
 * collector's lightweight locks do, so "Lock" means contention on a shared resource on every
 * engine.
 *
 * <table>
 *   <caption>Wait groups</caption>
 *   <tr><th>Group</th><th>Wait types</th></tr>
 *   <tr><td>CPU</td><td>no wait type while running or runnable, SOS_SCHEDULER_YIELD, THREADPOOL,
 *       CX* (parallel exchange: the work of the other threads), RESOURCE_GOVERNOR_IDLE</td></tr>
 *   <tr><td>IO</td><td>PAGEIOLATCH_*, IO_COMPLETION, ASYNC_IO_COMPLETION, WRITE_COMPLETION,
 *       BACKUPIO, IO_QUEUE_LIMIT, IO_RETRY, ASYNC_DISKPOOL_LOCK, DISKIO_SUSPEND,
 *       PREEMPTIVE_OS_WRITEFILE*, PREEMPTIVE_OS_READFILE*, PREEMPTIVE_OS_FLUSHFILEBUFFERS</td></tr>
 *   <tr><td>LOCK</td><td>LCK_M_*, PAGELATCH_*, LATCH_*, TRANSACTION_MUTEX, XACT*, DTC*,
 *       TRAN_MARKLATCH_*, MSQL_XACT_*</td></tr>
 *   <tr><td>COMMIT_LOG</td><td>WRITELOG, LOGBUFFER, LOGMGR*, LOG_RATE_GOVERNOR,
 *       POOL_LOG_RATE_GOVERNOR, INSTANCE_LOG_RATE_GOVERNOR, HADR_SYNC_COMMIT, CHKPT,
 *       WRITE_LOG_*</td></tr>
 *   <tr><td>NETWORK</td><td>ASYNC_NETWORK_IO, NET_WAITFOR_PACKET, PROXY_NETWORK_IO,
 *       EXTERNAL_SCRIPT_NETWORK_IO, OLEDB (linked servers), DBMIRROR_SEND, HADR_TRANSPORT_*</td></tr>
 *   <tr><td>OTHER</td><td>RESOURCE_SEMAPHORE* (memory grants), CMEMTHREAD, WAITFOR, other
 *       PREEMPTIVE_*, anything unknown</td></tr>
 * </table>
 *
 * <p>{@link #benign} lists the waits of idle background tasks that {@code sys.dm_os_wait_stats}
 * counts all the time (the list most monitoring tools exclude); the wait time metrics leave them
 * out.
 */
public final class SqlServerWaitGroups {
  private SqlServerWaitGroups() {}

  private static final Set<String> CPU =
      Set.of(
          "SOS_SCHEDULER_YIELD",
          "THREADPOOL",
          "CXPACKET",
          "CXCONSUMER",
          "CXSYNC_PORT",
          "CXSYNC_CONSUMER",
          "CXROWSET_SYNC",
          "RESOURCE_GOVERNOR_IDLE");

  private static final Set<String> IO =
      Set.of(
          "IO_COMPLETION",
          "ASYNC_IO_COMPLETION",
          "WRITE_COMPLETION",
          "BACKUPIO",
          "IO_QUEUE_LIMIT",
          "IO_RETRY",
          "ASYNC_DISKPOOL_LOCK",
          "DISKIO_SUSPEND",
          "PREEMPTIVE_OS_FLUSHFILEBUFFERS");

  private static final Set<String> LOCK = Set.of("TRANSACTION_MUTEX");

  private static final Set<String> COMMIT_LOG =
      Set.of(
          "WRITELOG",
          "LOGBUFFER",
          "LOG_RATE_GOVERNOR",
          "POOL_LOG_RATE_GOVERNOR",
          "INSTANCE_LOG_RATE_GOVERNOR",
          "HADR_SYNC_COMMIT",
          "CHKPT");

  private static final Set<String> NETWORK =
      Set.of(
          "ASYNC_NETWORK_IO",
          "NET_WAITFOR_PACKET",
          "PROXY_NETWORK_IO",
          "EXTERNAL_SCRIPT_NETWORK_IO",
          "OLEDB",
          "DBMIRROR_SEND");

  /**
   * Waits of idle background tasks and sleeping queues (not work that waits): left out of the wait
   * time metrics.
   */
  private static final Set<String> BENIGN =
      Set.of(
          "BROKER_EVENTHANDLER",
          "BROKER_RECEIVE_WAITFOR",
          "BROKER_TASK_STOP",
          "BROKER_TO_FLUSH",
          "BROKER_TRANSMITTER",
          "CHECKPOINT_QUEUE",
          "CHKPT",
          "CLR_AUTO_EVENT",
          "CLR_MANUAL_EVENT",
          "CLR_SEMAPHORE",
          "DBMIRROR_DBM_EVENT",
          "DBMIRROR_EVENTS_QUEUE",
          "DBMIRROR_WORKER_QUEUE",
          "DBMIRRORING_CMD",
          "DIRTY_PAGE_POLL",
          "DISPATCHER_QUEUE_SEMAPHORE",
          "EXECSYNC",
          "FSAGENT",
          "FT_IFTS_SCHEDULER_IDLE_WAIT",
          "FT_IFTSHC_MUTEX",
          "HADR_CLUSAPI_CALL",
          "HADR_FILESTREAM_IOMGR_IOCOMPLETION",
          "HADR_LOGCAPTURE_WAIT",
          "HADR_NOTIFICATION_DEQUEUE",
          "HADR_TIMER_TASK",
          "HADR_WORK_QUEUE",
          "KSOURCE_WAKEUP",
          "LAZYWRITER_SLEEP",
          "LOGMGR_QUEUE",
          "MEMORY_ALLOCATION_EXT",
          "ONDEMAND_TASK_QUEUE",
          "PARALLEL_REDO_DRAIN_WORKER",
          "PARALLEL_REDO_LOG_CACHE",
          "PARALLEL_REDO_TRAN_LIST",
          "PARALLEL_REDO_WORKER_SYNC",
          "PARALLEL_REDO_WORKER_WAIT_WORK",
          "PREEMPTIVE_XE_GETTARGETSTATE",
          "PWAIT_ALL_COMPONENTS_INITIALIZED",
          "PWAIT_DIRECTLOGCONSUMER_GETNEXT",
          "PWAIT_EXTENSIBILITY_CLEANUP_TASK",
          "QDS_ASYNC_QUEUE",
          "QDS_CLEANUP_STALE_QUERIES_TASK_MAIN_LOOP_SLEEP",
          "QDS_PERSIST_TASK_MAIN_LOOP_SLEEP",
          "QDS_SHUTDOWN_QUEUE",
          "REDO_THREAD_PENDING_WORK",
          "REQUEST_FOR_DEADLOCK_SEARCH",
          "RESOURCE_QUEUE",
          "SERVER_IDLE_CHECK",
          "SLEEP_BPOOL_FLUSH",
          "SLEEP_DBSTARTUP",
          "SLEEP_DCOMSTARTUP",
          "SLEEP_MASTERDBREADY",
          "SLEEP_MASTERMDREADY",
          "SLEEP_MASTERUPGRADED",
          "SLEEP_MSDBSTARTUP",
          "SLEEP_SYSTEMTASK",
          "SLEEP_TASK",
          "SLEEP_TEMPDBSTARTUP",
          "SNI_HTTP_ACCEPT",
          "SOS_WORK_DISPATCHER",
          "SP_SERVER_DIAGNOSTICS_SLEEP",
          "SQLTRACE_BUFFER_FLUSH",
          "SQLTRACE_INCREMENTAL_FLUSH_SLEEP",
          "SQLTRACE_WAIT_ENTRIES",
          "VDI_CLIENT_OTHER",
          "WAIT_FOR_RESULTS",
          "WAITFOR",
          "WAITFOR_TASKSHUTDOWN",
          "WAIT_XTP_RECOVERY",
          "WAIT_XTP_HOST_WAIT",
          "WAIT_XTP_OFFLINE_CKPT_NEW_LOG",
          "WAIT_XTP_CKPT_CLOSE",
          "XE_DISPATCHER_JOIN",
          "XE_DISPATCHER_WAIT",
          "XE_LIVE_TARGET_TVF",
          "XE_TIMER_EVENT");

  /**
   * The group of a session's wait.
   *
   * @param waitType the wait type, null or empty when the request is running or runnable
   */
  public static WaitGroup of(@Nullable String waitType) {
    if (waitType == null || waitType.isBlank()) {
      return WaitGroup.CPU;
    }
    String w = waitType.strip().toUpperCase(Locale.ROOT);
    if (CPU.contains(w) || w.startsWith("CXSYNC_")) {
      return WaitGroup.CPU;
    }
    if (w.startsWith("LCK_M_")
        || w.startsWith("PAGELATCH_")
        || w.startsWith("LATCH_")
        || w.startsWith("XACT")
        || w.startsWith("DTC")
        || w.startsWith("TRAN_MARKLATCH_")
        || w.startsWith("MSQL_XACT_")
        || LOCK.contains(w)) {
      return WaitGroup.LOCK;
    }
    if (w.startsWith("PAGEIOLATCH_")
        || w.startsWith("PREEMPTIVE_OS_WRITEFILE")
        || w.startsWith("PREEMPTIVE_OS_READFILE")
        || IO.contains(w)) {
      return WaitGroup.IO;
    }
    if (COMMIT_LOG.contains(w) || w.startsWith("LOGMGR") || w.startsWith("WRITE_LOG_")) {
      return WaitGroup.COMMIT_LOG;
    }
    if (NETWORK.contains(w) || w.startsWith("HADR_TRANSPORT_")) {
      return WaitGroup.NETWORK;
    }
    return WaitGroup.OTHER;
  }

  /** Whether a wait type is an idle background wait (left out of the wait time metrics). */
  public static boolean benign(@Nullable String waitType) {
    if (waitType == null) {
      return true;
    }
    String w = waitType.strip().toUpperCase(Locale.ROOT);
    return BENIGN.contains(w) || w.startsWith("SLEEP_") || w.startsWith("PREEMPTIVE_HADR_LEASE");
  }
}
