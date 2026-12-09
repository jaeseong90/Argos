/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import java.util.ArrayList;
import java.util.List;

/**
 * The fix hints of the PostgreSQL capabilities (docs/21 section 5.1: "고칠 SQL"): the statement to
 * run, with the monitoring account and database of the target, as the DBA would type it, and where
 * it differs on AWS (no superuser: the master user, parameter groups instead of {@code ALTER
 * SYSTEM}). English; shown under the translated reason in the collection status.
 */
final class PostgresHints {
  private PostgresHints() {}

  /** An identifier as SQL needs it (quoted unless it is a plain lower-case name). */
  static String ident(String name) {
    if (name.matches("[a-z_][a-z0-9_$]*")) {
      return name;
    }
    return '"' + name.replace("\"", "\"\"") + '"';
  }

  private static String who(PostgresProbe p) {
    return p.rds() ? "As the master user (rds_superuser), run" : "As a superuser, run";
  }

  /** The account lacks a grant the item needs. */
  static String privilege(PostgresProbe p) {
    if (p.v96()) {
      return who(p)
          + " the PostgreSQL 9.6 steps of the setup guide in database "
          + ident(p.database())
          + " (functions argos.pg_stat_activity() and argos.pg_stat_statements(boolean), EXECUTE"
          + " for "
          + ident(p.user())
          + ").";
    }
    return who(p) + ": GRANT pg_monitor TO " + ident(p.user()) + ";";
  }

  /** The account sees only its own sessions and statements. */
  static String monitor(PostgresProbe p) {
    return privilege(p)
        + " pg_monitor lets the account read every session's statement text; Argos masks literals"
        + " before it keeps anything.";
  }

  /** pg_stat_statements is not preloaded. */
  static String notLoaded(PostgresProbe p) {
    if (p.aurora()) {
      return "In the DB cluster parameter group, add pg_stat_statements to"
          + " shared_preload_libraries (keep the other entries), then reboot the writer and the"
          + " readers.";
    }
    if (p.rds()) {
      return "In the DB parameter group, add pg_stat_statements to shared_preload_libraries (keep"
          + " the other entries), then reboot the instance.";
    }
    return "Add pg_stat_statements to shared_preload_libraries in postgresql.conf, keeping the"
        + " libraries already listed (SHOW shared_preload_libraries;), then restart PostgreSQL.";
  }

  /** The extension is not created in the connection's database. */
  static String missing(PostgresProbe p) {
    return who(p)
        + " in database "
        + ident(p.database())
        + ": CREATE EXTENSION IF NOT EXISTS pg_stat_statements; (it also needs"
        + " pg_stat_statements in shared_preload_libraries).";
  }

  /** The extension's schema is not on the account's search_path. */
  static String notInPath(PostgresProbe p) {
    String schema = p.statements().schema();
    return who(p)
        + ": ALTER ROLE "
        + ident(p.user())
        + " SET search_path = \"$user\", public, "
        + (schema == null ? "<schema>" : ident(schema))
        + "; (Argos reconnects with the new setting at its next connection).";
  }

  /** What the search_path resolves is not the extension's function. */
  static String untrusted(PostgresProbe p) {
    return "The pg_stat_statements(boolean) that "
        + ident(p.user())
        + " finds first on its search_path is not the extension's (installed in "
        + (p.statements().schema() == null ? "?" : ident(p.statements().schema()))
        + "). Drop the other function, or set the account's search_path so the extension's schema"
        + " comes first; Argos does not call an impostor.";
  }

  /** track_activity_query_size is too small. */
  static String querySize(PostgresProbe p) {
    String now = " (now " + p.trackActivityQuerySize() + " bytes)";
    if (p.rds()) {
      return "In the DB "
          + (p.aurora() ? "cluster " : "")
          + "parameter group, set track_activity_query_size to 4096, then reboot"
          + now
          + ".";
    }
    return who(p) + ": ALTER SYSTEM SET track_activity_query_size = 4096; then restart" + now + ".";
  }

  /** The EXPLAIN function is not installed. */
  static String explainMissing(PostgresProbe p) {
    return who(p)
        + " the setup step for plans in database "
        + ident(p.database())
        + ": it creates schema argos and the function argos.explain_statement(text) owned by the"
        + " role argos_explain, with EXECUTE only for "
        + ident(p.user())
        + ".";
  }

  /** The EXPLAIN function is unsafe to call. */
  static String explainUnsafe(PostgresProbe p, PostgresProbe.Helper h) {
    List<String> problems = new ArrayList<>();
    if (h.ownerSuper()) {
      problems.add("it is owned by a superuser");
    }
    if (!h.securityDefiner()) {
      problems.add("it is not SECURITY DEFINER");
    }
    if (!h.fixedSearchPath()) {
      problems.add("it has no fixed search_path");
    }
    if (h.publicExecute()) {
      problems.add(
          "everyone may run it (REVOKE ALL ON FUNCTION argos.explain_statement(text) FROM"
              + " PUBLIC;)");
    }
    return "argos.explain_statement in database "
        + ident(p.database())
        + " is not used: "
        + String.join(", ", problems)
        + ". Recreate it with the setup step for plans.";
  }

  /** The account may not call the EXPLAIN function. */
  static String explainGrant(PostgresProbe p) {
    return who(p)
        + " in database "
        + ident(p.database())
        + ": GRANT USAGE ON SCHEMA argos TO "
        + ident(p.user())
        + "; GRANT EXECUTE ON FUNCTION argos.explain_statement(text) TO "
        + ident(p.user())
        + ";";
  }

  /** pg_stat_statements is full and evicts. */
  static String evicting(PostgresProbe p) {
    String where =
        p.rds()
            ? "in the DB " + (p.aurora() ? "cluster " : "") + "parameter group, then reboot"
            : "(ALTER SYSTEM SET pg_stat_statements.max = 10000;), then restart";
    return "pg_stat_statements is full and discards statements; raise pg_stat_statements.max "
        + where
        + ".";
  }
}
