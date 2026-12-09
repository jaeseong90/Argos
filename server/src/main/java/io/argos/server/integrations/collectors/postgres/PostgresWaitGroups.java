/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The fixed table from PostgreSQL wait events ({@code pg_stat_activity.wait_event_type} and {@code
 * wait_event}) to the wait groups of docs/21 section 3.4 (unit tested, {@code
 * PostgresWaitGroupsTest}).
 *
 * <table>
 *   <caption>Wait groups</caption>
 *   <tr><th>Group</th><th>wait_event_type : wait_event</th></tr>
 *   <tr><td>CPU</td><td>no wait event while active; Aurora's {@code CPU} pseudo event</td></tr>
 *   <tr><td>COMMIT_LOG</td><td>{@code IO}: WALSync, WALWrite, WALInitSync, WALInitWrite,
 *       XactSync (Aurora), AuroraStorageLogAllocate (Aurora); {@code LWLock} (and 9.6 {@code
 *       LWLockNamed}/{@code LWLockTranche}): WALWrite, WALWriteLock, WALInsert, WALInsertLock,
 *       wal_insert, WALBufMapping, WALBufMappingLock, SyncRep, SyncRepLock; {@code IPC}:
 *       SyncRep</td></tr>
 *   <tr><td>IO</td><td>every other {@code IO} event (DataFileRead, BufFileRead, WALRead,
 *       Aurora's optimized reads ...)</td></tr>
 *   <tr><td>LOCK</td><td>{@code Lock} (heavyweight: relation, tuple, transactionid ...), every
 *       other {@code LWLock}, {@code BufferPin}</td></tr>
 *   <tr><td>NETWORK</td><td>{@code Client} (ClientRead, ClientWrite, SSLOpenServer,
 *       WalSenderWaitForWAL ...)</td></tr>
 *   <tr><td>OTHER</td><td>{@code Activity}, {@code IPC} (but SyncRep), {@code Timeout} (PgSleep,
 *       VacuumDelay ...), {@code Extension}, {@code InjectionPoint}, anything unknown</td></tr>
 * </table>
 */
public final class PostgresWaitGroups {
  private PostgresWaitGroups() {}

  private static final Set<String> COMMIT_IO =
      Set.of(
          "WALSync",
          "WALWrite",
          "WALInitSync",
          "WALInitWrite",
          "XactSync",
          "AuroraStorageLogAllocate");

  private static final Set<String> COMMIT_LWLOCK =
      Set.of(
          "WALWrite",
          "WALWriteLock",
          "WALInsert",
          "WALInsertLock",
          "wal_insert",
          "WALBufMapping",
          "WALBufMappingLock",
          "SyncRep",
          "SyncRepLock");

  /**
   * The group of an active session's wait.
   *
   * @param type {@code wait_event_type}, null when the session waits for nothing
   * @param event {@code wait_event}, or null
   */
  public static WaitGroup of(@Nullable String type, @Nullable String event) {
    if (type == null || type.isEmpty()) {
      return WaitGroup.CPU;
    }
    String e = event == null ? "" : event;
    return switch (type) {
      case "CPU" -> WaitGroup.CPU;
      case "Lock", "BufferPin" -> WaitGroup.LOCK;
      case "LWLock", "LWLockNamed", "LWLockTranche" ->
          COMMIT_LWLOCK.contains(e) ? WaitGroup.COMMIT_LOG : WaitGroup.LOCK;
      case "IO" -> COMMIT_IO.contains(e) ? WaitGroup.COMMIT_LOG : WaitGroup.IO;
      case "IPC" -> "SyncRep".equals(e) ? WaitGroup.COMMIT_LOG : WaitGroup.OTHER;
      case "Client" -> WaitGroup.NETWORK;
      default -> WaitGroup.OTHER;
    };
  }
}
