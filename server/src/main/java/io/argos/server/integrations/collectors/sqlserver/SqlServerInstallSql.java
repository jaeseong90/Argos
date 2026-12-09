/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.InstallScript.Step;
import io.argos.server.integrations.spi.dbm.InstallSqlProvider;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server setup SQL (docs/21 sections 3.3, 5.1 and 5.4) for self-hosted servers and Amazon
 * RDS for SQL Server, 2012 to 2025. Least privilege: a SQL login that can read server state and
 * metadata but no user data.
 *
 * <p>What each grant opens: {@code VIEW SERVER STATE} (2022 and later: the narrower {@code VIEW
 * SERVER PERFORMANCE STATE}) lets the login read the dynamic management views: every session's
 * current statement and every cached statement's text and plan, including other users' SQL texts
 * and the parameter values compiled into plans (Argos masks literals before it keeps anything), and
 * the extended event sessions (deadlock reports). {@code VIEW ANY DEFINITION} lets it read the
 * metadata of every database (index lists, object names), never rows. {@code CONNECT ANY DATABASE}
 * (2014 and later) lets it connect to every database without a user in each; on 2012 a user is
 * created in each listed database. {@code SELECT} on {@code msdb.dbo.backupset} gives the backup
 * age. None of them allows a write, a DDL or reading a user table.
 *
 * <p>SQL Server has no per-login limits on statements (the session limits are set by Argos on each
 * connection: lock timeout, deadlock priority, isolation, {@code MAXDOP 1}), and no per-login
 * connection limit without a logon trigger; Resource Governor (Enterprise) can cap the login's CPU
 * and memory (note). Argos shows this script; it never runs it.
 */
public final class SqlServerInstallSql implements InstallSqlProvider {

  /** The newest major version the script is written for when the server's is not known. */
  public static final int NEWEST = 17;

  /** The optional extended event session that keeps deadlock reports for Argos. */
  static final String DEADLOCK_SESSION = "argos_deadlocks";

  private static final String Q = SqlServerQueryMetricsItem.ID;
  private static final String A = SqlServerActivityItem.ID;
  private static final String P = SqlServerPlansItem.ID;
  private static final String D = SqlServerDeadlocksItem.ID;
  private static final String M = SqlServerMetricsItem.ID;
  private static final String S = SqlServerSettingsItem.ID;
  private static final String I = SqlServerIndexesItem.ID;

  /** The setup SQL provider. */
  public SqlServerInstallSql() {}

  @Override
  public DatabaseIdentity.Vendor vendor() {
    return DatabaseIdentity.Vendor.SQLSERVER;
  }

  @Override
  public InstallScript script(
      Variant variant, @Nullable String serverVersion, String username, List<String> databases) {
    int parsed = SqlServerProbe.major(serverVersion);
    boolean known = parsed >= 11;
    int major = known ? parsed : NEWEST;
    String login = SqlServerProbe.quoted(username);
    boolean rds = variant == Variant.AWS_RDS;
    String admin =
        rds ? "the RDS master user" : "a member of sysadmin (or securityadmin and the grants)";
    List<Step> steps = new ArrayList<>();
    List<String> notes = new ArrayList<>();

    StringBuilder server = new StringBuilder();
    server.append("USE [master];\n");
    server
        .append("CREATE LOGIN ")
        .append(login)
        .append(
            " WITH PASSWORD = N'<password>', CHECK_POLICY = ON, DEFAULT_DATABASE = [master];\n");
    server.append("CREATE USER ").append(login).append(" FOR LOGIN ").append(login).append(";\n");
    if (major >= SqlServerProbe.V2022) {
      server.append("GRANT VIEW SERVER PERFORMANCE STATE TO ").append(login).append(";\n");
    } else {
      server.append("GRANT VIEW SERVER STATE TO ").append(login).append(";\n");
    }
    server.append("GRANT VIEW ANY DEFINITION TO ").append(login).append(";\n");
    if (major >= 12) {
      server.append("GRANT CONNECT ANY DATABASE TO ").append(login).append(";\n");
    }
    steps.add(
        new Step(
            "Create the read-only monitoring login and let it read server state and metadata"
                + " (no user data).",
            server.toString(),
            admin,
            "master",
            List.of(Q, A, P, D, M, S, I)));

    steps.add(
        new Step(
            "Let the login read the backup history in msdb for the backup age metrics.",
            "USE [msdb];\nCREATE USER "
                + login
                + " FOR LOGIN "
                + login
                + ";\nGRANT SELECT ON [dbo].[backupset] TO "
                + login
                + ";\n",
            admin,
            "msdb",
            List.of(M)));

    if (known && major < 12) {
      List<String> dbs = databases.isEmpty() ? List.of("<database>") : databases;
      for (String db : dbs) {
        String quoted = SqlServerProbe.quoted(db);
        steps.add(
            new Step(
                "SQL Server 2012 has no CONNECT ANY DATABASE: create a user for the login in each"
                    + " database Argos connects to or reads indexes of.",
                "USE " + quoted + ";\nCREATE USER " + login + " FOR LOGIN " + login + ";\n",
                admin,
                db,
                List.of(I)));
      }
    } else if (!known) {
      notes.add(
          "SQL Server 2012 has no CONNECT ANY DATABASE: there, leave that grant out and create a"
              + " user for the login in each database Argos connects to"
              + " (CREATE USER ... FOR LOGIN ...).");
    }
    if (!known || major >= SqlServerProbe.V2022) {
      notes.add(
          "On SQL Server 2022 and later VIEW SERVER PERFORMANCE STATE is enough; before 2022 grant"
              + " VIEW SERVER STATE instead (it is the only server state permission there).");
    }

    steps.add(
        new Step(
            "Optional: keep deadlock reports in a small session of Argos's own (the built-in"
                + " system_health session is read when this one is absent; its ring buffer keeps"
                + " only recent events).",
            "CREATE EVENT SESSION ["
                + DEADLOCK_SESSION
                + "] ON SERVER\n"
                + "  ADD EVENT sqlserver.xml_deadlock_report\n"
                + "  ADD TARGET package0.ring_buffer (SET max_memory = 2048)\n"
                + "  WITH (MAX_MEMORY = 2048 KB, EVENT_RETENTION_MODE = ALLOW_SINGLE_EVENT_LOSS,"
                + " MAX_DISPATCH_LATENCY = 30 SECONDS, STARTUP_STATE = ON);\n"
                + "ALTER EVENT SESSION ["
                + DEADLOCK_SESSION
                + "] ON SERVER STATE = START;\n",
            admin,
            "master",
            List.of(D)));

    if (rds) {
      notes.add(
          "Amazon RDS: run the script as the master user. RDS keeps sysadmin to itself; the master"
              + " user holds these permissions WITH GRANT OPTION.");
    } else {
      notes.add(
          "Optional, Enterprise edition: a Resource Governor workload group for the login"
              + " (MAX_DOP = 1, REQUEST_MAX_CPU_TIME_SEC, REQUEST_MAX_MEMORY_GRANT_PERCENT) with a"
              + " classifier function caps its cost on the server.");
    }
    notes.add(
        "The login can read other users' SQL texts and the parameter values compiled into cached"
            + " plans; Argos masks literals before it keeps anything (docs: Database Monitoring,"
            + " privacy).");
    notes.add(
        "Revoke: DROP USER in each database, then DROP LOGIN "
            + login
            + "; (and DROP EVENT SESSION ["
            + DEADLOCK_SESSION
            + "] ON SERVER; if created).");
    return new InstallScript(steps, notes);
  }
}
