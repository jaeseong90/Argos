/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One deadlock the database recorded (docs/21 section 1, "데드락": SQL Server reads them from the
 * {@code system_health} extended event session). The core masks every text before it keeps the
 * summary (docs/21 section 6).
 *
 * @param at when the deadlock happened (the database's time, converted to an instant)
 * @param id the engine's id of the report, stable across reads (for de-duplication)
 * @param victimSessionId the session the engine chose as victim, or null
 * @param processes the sessions involved
 * @param rawReport the engine's report document (SQL Server deadlock XML), raw, or null
 */
public record DeadlockReport(
    Instant at,
    String id,
    @Nullable String victimSessionId,
    List<Participant> processes,
    @Nullable String rawReport) {

  /** Checks and copies. */
  public DeadlockReport {
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(id, "id");
    processes = processes == null ? List.of() : List.copyOf(processes);
  }

  /**
   * One session of a deadlock.
   *
   * @param sessionId the session id
   * @param victim whether the engine killed it
   * @param database the database, or null
   * @param user the login, or null
   * @param applicationName the client program, or null
   * @param waitResource the resource it waited for (for example {@code KEY: 5:72057594...}), or
   *     null
   * @param lockMode the lock mode it requested, or null
   * @param statementText the statement it ran, raw, or null
   */
  public record Participant(
      String sessionId,
      boolean victim,
      @Nullable String database,
      @Nullable String user,
      @Nullable String applicationName,
      @Nullable String waitResource,
      @Nullable String lockMode,
      @Nullable String statementText) {

    /** Checks the id. */
    public Participant {
      Objects.requireNonNull(sessionId, "sessionId");
    }
  }
}
