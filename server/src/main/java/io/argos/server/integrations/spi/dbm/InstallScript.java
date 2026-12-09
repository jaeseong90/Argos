/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The setup SQL a DBA runs to prepare a database for monitoring (docs/21 section 5.1): the
 * read-only monitoring account with its server-side limits (section 3.3), its grants and the engine
 * features the collectors read. Shown in the UI to copy; Argos never runs it.
 *
 * @param steps the steps in order
 * @param notes things the script cannot do (a restart for {@code shared_preload_libraries}, a
 *     parameter group change on AWS), in English
 */
public record InstallScript(List<Step> steps, List<String> notes) {

  /** Copies. */
  public InstallScript {
    steps = List.copyOf(steps);
    notes = notes == null ? List.of() : List.copyOf(notes);
  }

  /**
   * One step.
   *
   * @param purpose why it is needed, in English (one sentence)
   * @param sql the statements, with the password as the placeholder {@code <password>}
   * @param connectAs who runs it (for example "a superuser", "the rds_superuser master user")
   * @param database the database to run it in, or null for any (PostgreSQL extensions and functions
   *     are per database)
   * @param requiredFor the collection item ids that need it
   */
  public record Step(
      String purpose,
      String sql,
      String connectAs,
      @Nullable String database,
      List<String> requiredFor) {

    /** Checks and copies. */
    public Step {
      Objects.requireNonNull(purpose, "purpose");
      Objects.requireNonNull(sql, "sql");
      Objects.requireNonNull(connectAs, "connectAs");
      requiredFor = requiredFor == null ? List.of() : List.copyOf(requiredFor);
    }
  }
}
