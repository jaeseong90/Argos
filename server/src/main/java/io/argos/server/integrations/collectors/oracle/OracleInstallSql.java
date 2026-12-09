/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.InstallScript.Step;
import io.argos.server.integrations.spi.dbm.InstallSqlProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle setup SQL (docs/21 sections 3.3, 5.1 and 5.4, C-298) for self-hosted databases and
 * Amazon RDS for Oracle, 11g to 23ai. Least privilege: an account that may log in and read the
 * views of {@link OracleViews#ALLOWED}, granted one by one; never {@code SELECT_CATALOG_ROLE},
 * {@code SELECT ANY DICTIONARY} or {@code SELECT ANY TABLE} (they would open every dictionary view,
 * the Diagnostics Pack ones included, or user data).
 *
 * <p>What each grant opens: {@code V$SQLSTATS}, {@code V$SQL} and {@code V$SQL_PLAN} show every
 * user's statement texts with their literals and the cached plans (Argos masks literals before it
 * keeps anything); {@code V$SESSION} shows who is connected, from where and what they run; the
 * {@code DBA_*} views show the metadata of every index, never rows. None of them allows a write, a
 * DDL or reading a user table, and no bind value view ({@code V$SQL_BIND_CAPTURE}) is granted.
 *
 * <p>The account gets a profile that caps it on the server: {@code SESSIONS_PER_USER}, {@code
 * CPU_PER_CALL} and {@code LOGICAL_READS_PER_CALL} (enforced when {@code RESOURCE_LIMIT} is {@code
 * TRUE}, the default from 12.1.0.2), and the session limits Argos sets on each connection.
 *
 * <p>Multitenant (12c and later): a local account in a pluggable database monitors that PDB (one
 * target per PDB). An account whose name starts with {@code C##} is a common user created in the
 * root with {@code CONTAINER = ALL} and {@code CONTAINER_DATA = ALL}: from the root it sees every
 * PDB's statements and sessions. Argos shows this script; it never runs it.
 */
public final class OracleInstallSql implements InstallSqlProvider {

  /** The newest major version the script is written for when the database's is not known. */
  public static final int NEWEST = 23;

  /** The profile of the monitoring account (a common profile adds the {@code C##} prefix). */
  static final String PROFILE = "ARGOS_MONITOR";

  /** Sessions the account may open at once (the runner uses one per target). */
  static final int SESSIONS_PER_USER = 5;

  /** CPU per call in hundredths of a second (30 s, above the 5 s statement timeout). */
  static final int CPU_PER_CALL = 3_000;

  /** Logical reads per call (blocks). */
  static final int LOGICAL_READS_PER_CALL = 10_000_000;

  /** An unquoted Oracle identifier (stored upper case), optionally a common user's. */
  private static final Pattern IDENTIFIER = Pattern.compile("(?i)(C##)?[A-Z][A-Z0-9_$#]{0,123}");

  private static final String Q = OracleQueryMetricsItem.ID;
  private static final String A = OracleActivityItem.ID;
  private static final String P = OraclePlansItem.ID;
  private static final String M = OracleMetricsItem.ID;
  private static final String S = OracleSettingsItem.ID;
  private static final String I = OracleIndexesItem.ID;

  /** The items that read each view (the probe reads {@code V$INSTANCE} and the rest for all). */
  static final Map<String, List<String>> READ_BY =
      Map.ofEntries(
          Map.entry("V$INSTANCE", List.of(Q, A, P, M, S, I)),
          Map.entry("V$DATABASE", List.of(Q, A, P, M, S, I)),
          Map.entry("V$CONTAINERS", List.of(Q, A, P, I)),
          Map.entry("V$PARAMETER", List.of(Q, S, I)),
          Map.entry("V$SPPARAMETER", List.of(S)),
          Map.entry("V$SQLSTATS", List.of(Q, P)),
          Map.entry("V$SQL", List.of(A)),
          Map.entry("V$SQL_PLAN", List.of(P)),
          Map.entry("V$SESSION", List.of(A, M)),
          Map.entry("V$TRANSACTION", List.of(A)),
          Map.entry("V$SYSSTAT", List.of(M)),
          Map.entry("V$SYSTEM_WAIT_CLASS", List.of(M)),
          Map.entry("V$RESOURCE_LIMIT", List.of(M)),
          Map.entry("V$SGA", List.of(M)),
          Map.entry("V$PGASTAT", List.of(M)),
          Map.entry("V$DATAGUARD_STATS", List.of(M)),
          Map.entry("DBA_INDEXES", List.of(I)),
          Map.entry("DBA_IND_COLUMNS", List.of(I)),
          Map.entry("DBA_CONSTRAINTS", List.of(I)),
          Map.entry("DBA_TABLESPACES", List.of(M)),
          Map.entry("DBA_TABLESPACE_USAGE_METRICS", List.of(M)),
          Map.entry("DBA_INDEX_USAGE", List.of(I)),
          Map.entry("V$INDEX_USAGE_INFO", List.of(I)));

  /** The setup SQL provider. */
  public OracleInstallSql() {}

  @Override
  public DatabaseIdentity.Vendor vendor() {
    return DatabaseIdentity.Vendor.ORACLE;
  }

  @Override
  public InstallScript script(
      Variant variant, @Nullable String serverVersion, String username, List<String> databases) {
    if (username == null || !IDENTIFIER.matcher(username).matches()) {
      throw new IllegalArgumentException(
          "the account name must be an unquoted Oracle identifier (letters, digits, _ $ #)");
    }
    int parsed = OracleProbe.number(serverVersion, 1);
    boolean known = parsed >= 11;
    int major = known ? parsed : NEWEST;
    int minor = known ? OracleProbe.number(serverVersion, 2) : 0;
    boolean rds = variant == Variant.AWS_RDS;
    String user = username.toUpperCase(Locale.ROOT);
    boolean common = !rds && major >= 12 && user.startsWith("C##");
    String profile = common ? "C##" + PROFILE : PROFILE;
    String all = common ? " CONTAINER = ALL" : "";
    List<String> views = views(major, minor);

    List<Step> steps = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    String admin;
    if (rds) {
      admin = "the RDS master user";
    } else if (common) {
      admin = "SYS AS SYSDBA, connected to CDB$ROOT";
    } else {
      // Only SYS can grant its views: a DBA's GRANT ANY OBJECT PRIVILEGE does not reach SYS
      // objects (ORA-01031), whatever O7_DICTIONARY_ACCESSIBILITY was.
      admin =
          major >= 12
              ? "SYS AS SYSDBA, connected to the pluggable database (or the non-CDB)"
              : "SYS AS SYSDBA";
    }
    List<String> pdbs = common || rds || databases.isEmpty() ? List.of() : databases;
    List<@Nullable String> places = new ArrayList<>(pdbs);
    if (places.isEmpty()) {
      places.add(null);
    }
    for (String pdb : places) {
      String prefix = pdb == null ? "" : "ALTER SESSION SET CONTAINER = " + pdb + ";\n";
      String connect = pdb == null ? admin : "SYS AS SYSDBA, connected to CDB$ROOT";
      StringBuilder account = new StringBuilder(prefix);
      account
          .append("CREATE PROFILE ")
          .append(profile)
          .append(" LIMIT\n  SESSIONS_PER_USER ")
          .append(SESSIONS_PER_USER)
          .append("\n  CPU_PER_CALL ")
          .append(CPU_PER_CALL)
          .append("\n  LOGICAL_READS_PER_CALL ")
          .append(LOGICAL_READS_PER_CALL)
          .append("\n  FAILED_LOGIN_ATTEMPTS 10")
          .append(all)
          .append(";\n");
      account
          .append("CREATE USER ")
          .append(user)
          .append(" IDENTIFIED BY \"<password>\" PROFILE ")
          .append(profile)
          .append(all)
          .append(";\n");
      account.append("GRANT CREATE SESSION TO ").append(user).append(all).append(";\n");
      steps.add(
          new Step(
              "Create the monitoring account with a profile that caps its sessions, CPU and reads"
                  + " per call; it may only log in.",
              account.toString(),
              connect,
              pdb,
              List.of(Q, A, P, M, S, I)));

      steps.add(
          new Step(
              "Let it read the dynamic performance views Argos uses, one by one (no catalog role,"
                  + " no Diagnostics or Tuning Pack object).",
              prefix + grants(views, false, user, rds, all),
              connect,
              pdb,
              items(views, false)));

      steps.add(
          new Step(
              "Let it read index and tablespace metadata (never rows); without these grants the"
                  + " index list covers only the tables the account may access.",
              prefix + grants(views, true, user, rds, all),
              connect,
              pdb,
              items(views, true)));
    }

    if (common) {
      steps.add(
          new Step(
              "Let the common user see the rows of every pluggable database from the root.",
              "ALTER USER " + user + " SET CONTAINER_DATA = ALL CONTAINER = CURRENT;\n",
              admin,
              "CDB$ROOT",
              List.of(Q, A, P, M)));
    } else if (!rds && (!known || major >= 12)) {
      notes.add(
          "Multitenant: a local account monitors the pluggable database it is created in (one"
              + " Argos target per PDB). To monitor every PDB from the root, name the account C##..."
              + " (a common user): the script then grants with CONTAINER = ALL and sets"
              + " CONTAINER_DATA = ALL.");
    }

    if (!known || major < 12) {
      notes.add(
          "Oracle 11g: the profile's CPU and read limits apply only with RESOURCE_LIMIT = TRUE"
              + " (ALTER SYSTEM SET RESOURCE_LIMIT = TRUE SCOPE = BOTH; the default from 12.1.0.2)."
              + " V$CONTAINERS does not exist there and is not granted.");
    }
    if (!rds) {
      notes.add(
          "Run it as SYS AS SYSDBA: only SYS can grant SELECT on its V_$ and DBA_ views (a DBA"
              + " gets ORA-01031, GRANT ANY OBJECT PRIVILEGE does not reach SYS objects).");
    }
    if (rds) {
      notes.add(
          "Amazon RDS for Oracle: run the script as the master user, connected to the database"
              + " (for a container database, to the PDB). RDS does not allow GRANT on SYS objects;"
              + " rdsadmin.rdsadmin_util.grant_sys_object grants each view. RESOURCE_LIMIT is set"
              + " in the DB parameter group.");
    }
    notes.add(
        "Do not grant SELECT_CATALOG_ROLE, SELECT ANY DICTIONARY or SELECT ANY TABLE: Argos reads"
            + " only the views granted above and no object of the Diagnostics or Tuning Pack, so"
            + " CONTROL_MANAGEMENT_PACK_ACCESS may stay NONE.");
    notes.add(
        "The account can read other users' SQL texts with their literals and see who is connected"
            + " from where; Argos masks literals before it keeps anything and reads no bind values"
            + " (docs: Database Monitoring, privacy).");
    notes.add(
        "Password expiry of the profile's PASSWORD_LIFE_TIME stops collection when it passes;"
            + " change the password in Argos together with ALTER USER "
            + user
            + " IDENTIFIED BY ...");
    notes.add(
        "Revoke: DROP USER "
            + user
            + " CASCADE; DROP PROFILE "
            + profile
            + ";"
            + (common ? " (in the root)." : " (where they were created)."));
    return new InstallScript(steps, notes);
  }

  /** {@link #views(int, int)} of the first release of a major version. */
  static List<String> views(int major) {
    return views(major, 0);
  }

  /**
   * The views to grant on this release: V$CONTAINERS from 12c, the index usage tracking views
   * ({@code DBA_INDEX_USAGE}, {@code V$INDEX_USAGE_INFO}) from 12.2.
   */
  static List<String> views(int major, int minor) {
    boolean v122 = major > 12 || (major == 12 && minor >= 2);
    List<String> out = new ArrayList<>();
    for (String v : OracleViews.PERFORMANCE_VIEWS.keySet()) {
      if ((major < 12 && v.equals("V$CONTAINERS"))
          || (!v122 && OracleViews.FROM_12_2.contains(v))) {
        continue;
      }
      out.add(v);
    }
    for (String v : OracleViews.DICTIONARY_VIEWS.keySet()) {
      if (!v122 && OracleViews.FROM_12_2.contains(v)) {
        continue;
      }
      out.add(v);
    }
    return out;
  }

  private static String grants(
      List<String> views, boolean dictionary, String user, boolean rds, String all) {
    StringBuilder sb = new StringBuilder();
    for (String v : views) {
      if (v.startsWith("DBA_") != dictionary) {
        continue;
      }
      String object = OracleViews.grantName(v);
      if (rds) {
        sb.append("EXEC rdsadmin.rdsadmin_util.grant_sys_object('")
            .append(object)
            .append("', '")
            .append(user)
            .append("', 'SELECT');\n");
      } else {
        sb.append("GRANT SELECT ON SYS.")
            .append(object)
            .append(" TO ")
            .append(user)
            .append(all)
            .append(";\n");
      }
    }
    return sb.toString();
  }

  private static List<String> items(List<String> views, boolean dictionary) {
    List<String> out = new ArrayList<>();
    for (String v : views) {
      if (v.startsWith("DBA_") != dictionary) {
        continue;
      }
      for (String item : READ_BY.getOrDefault(v, List.of())) {
        if (!out.contains(item)) {
          out.add(item);
        }
      }
    }
    return out;
  }
}
