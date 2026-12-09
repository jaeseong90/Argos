/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One session of an activity snapshot (docs/21 section 3.1, "활성 세션").
 *
 * @param sessionId the engine's session id as text (PostgreSQL pid, MySQL processlist id, SQL
 *     Server session_id, Oracle {@code sid,serial#})
 * @param database the database or schema, or null
 * @param user the database user, or null (an operational identifier, docs/21 section 6)
 * @param applicationName PostgreSQL {@code application_name}, MySQL {@code program_name} attribute,
 *     SQL Server {@code program_name}, Oracle {@code program}/{@code module}, or null
 * @param clientAddress the client address as the database reports it, or null; raw: the core
 *     applies the IP collection mode
 * @param state the common state
 * @param background whether it is the engine's own background process, not a client session
 * @param waitGroup the wait group, or null when the session is not active
 * @param waitEvent the engine's wait event name ({@code LWLock:BufferMapping}, {@code
 *     wait/io/file/innodb}, {@code PAGEIOLATCH_SH}, {@code db file sequential read}), or null
 * @param transactionStart when its open transaction began, or null
 * @param statementStart when its current or last statement began, or null
 * @param stateSince when it entered the state, or null
 * @param sourceId the statistics row of its statement, if the engine links them (PostgreSQL 14+
 *     {@code query_id}, SQL Server {@code query_hash}, Oracle {@code sql_id}), else null
 * @param text the current or last statement text, raw, or null
 * @param textTruncated whether the database cut the text
 * @param blockedBy the session ids holding the locks this session waits for (empty when none)
 */
public record SessionSample(
    String sessionId,
    @Nullable String database,
    @Nullable String user,
    @Nullable String applicationName,
    @Nullable String clientAddress,
    SessionState state,
    boolean background,
    @Nullable WaitGroup waitGroup,
    @Nullable String waitEvent,
    @Nullable Instant transactionStart,
    @Nullable Instant statementStart,
    @Nullable Instant stateSince,
    @Nullable String sourceId,
    @Nullable String text,
    boolean textTruncated,
    List<String> blockedBy) {

  /** Checks and copies. */
  public SessionSample {
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(state, "state");
    blockedBy = blockedBy == null ? List.of() : List.copyOf(blockedBy);
  }
}
