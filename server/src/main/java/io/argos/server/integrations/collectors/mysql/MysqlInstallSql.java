/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.InstallSqlProvider;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The MySQL setup SQL (docs/21 sections 3.3, 5.1 and 5.4) for self-hosted servers, Amazon RDS and
 * Aurora MySQL, MySQL 5.6 to 9.x (MariaDB as far as it goes). Argos shows it; it never runs it.
 *
 * <p>Least privilege. The monitoring account gets PROCESS (other sessions, InnoDB transactions,
 * locks and metrics: MySQL hides them silently without it; it also shows other users' statement
 * texts, which Argos masks before it keeps them), REPLICATION CLIENT (replica status) and SELECT on
 * {@code performance_schema} only: no SELECT on any application table. MySQL has no per-account
 * session variables, so its server-side limit is {@code MAX_USER_CONNECTIONS 3}; Argos sets {@code
 * max_execution_time} (5.7.8+), {@code lock_wait_timeout}, {@code innodb_lock_wait_timeout} and a
 * read-only transaction on each session, and a JDBC timeout on every statement.
 *
 * <p>EXPLAIN without SELECT on the data. {@code argos.explain_statement(schema, statement)} (SQL
 * SECURITY INVOKER: it runs as the monitoring account, which may only call it) checks the statement
 * and calls the {@code explain_statement} procedure of that schema; a stored procedure runs with
 * its schema as the default database, so unqualified table names resolve as the application's. Each
 * schema's procedure is owned by {@value #EXPLAIN_ACCOUNT} ({@code ACCOUNT LOCK}, an unusable
 * password: nobody logs in as it), which may SELECT and SHOW VIEW in the listed schemas and run
 * nothing else: a stored function in an explained statement is refused for want of EXECUTE, and the
 * procedure refuses statements that name one, and statements that name a view (a view runs with its
 * definer's rights, and a function in it can be evaluated while planning a constant lookup). Both
 * procedures accept only one SELECT without {@code INTO}, comments, semicolons or functions with
 * side effects, at most 16,384 characters, and plan it with a 1-second metadata lock timeout;
 * nothing is executed. On RDS and Aurora the master user cannot create objects owned by another
 * account (no SUPER, no SET_USER_ID), so the schema procedures are owned by the master user and
 * rely on these checks.
 */
public final class MysqlInstallSql implements InstallSqlProvider {

  /** The account that owns the per-schema EXPLAIN procedures (self-hosted). */
  public static final String EXPLAIN_ACCOUNT = "argos_explain";

  /** The schema of the EXPLAIN router. */
  public static final String SCHEMA = "argos";

  /** The schema placeholder when the operator named none. */
  public static final String SCHEMA_PLACEHOLDER = "<schema>";

  /** The consumers the collectors read. */
  public static final List<String> CONSUMERS =
      List.of(
          MysqlProbe.GLOBAL_INSTRUMENTATION,
          MysqlProbe.THREAD_INSTRUMENTATION,
          MysqlProbe.STATEMENTS_DIGEST,
          MysqlProbe.STATEMENTS_CURRENT,
          MysqlProbe.STATEMENTS_HISTORY,
          MysqlProbe.WAITS_CURRENT);

  private static final String Q = MysqlQueryMetricsItem.ID;
  private static final String A = MysqlActivityItem.ID;
  private static final String P = MysqlPlansItem.ID;
  private static final String M = MysqlMetricsItem.ID;
  private static final String S = MysqlSettingsItem.ID;
  private static final String I = MysqlIndexesItem.ID;

  @Override
  public DatabaseIdentity.Vendor vendor() {
    return DatabaseIdentity.Vendor.MYSQL;
  }

  @Override
  public InstallScript script(
      Variant variant, @Nullable String serverVersion, String username, List<String> databases) {
    MysqlVersion v = MysqlVersion.ofSetting(serverVersion);
    boolean aws = variant.aws();
    String u = literal(username) + "@'%'";
    String admin =
        aws
            ? "the master user"
            : "an administrator (root, or an account with CREATE USER, GRANT OPTION and"
                + " SYSTEM_USER or SUPER)";
    List<String> schemas =
        databases == null || databases.isEmpty()
            ? List.of(SCHEMA_PLACEHOLDER)
            : databases.stream().filter(d -> d != null && !d.isBlank()).distinct().toList();
    if (schemas.isEmpty()) {
      schemas = List.of(SCHEMA_PLACEHOLDER);
    }
    List<InstallScript.Step> steps = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    List<String> all = List.of(ConnectionItem.ID, Q, A, P, M, S, I);

    steps.add(
        new InstallScript.Step(
            "Create the monitoring account with at most 3 connections (Argos keeps one per target;"
                + " MySQL has no per-account timeouts, Argos sets them on each session).",
            createAccount(v, u),
            admin,
            null,
            all));

    steps.add(
        new InstallScript.Step(
            "Let the account see every session, InnoDB transaction, lock wait and InnoDB metric"
                + " (PROCESS; it also shows other users' statement texts, which Argos masks before"
                + " it keeps them), the replica status, and read the Performance Schema (statement"
                + " statistics, waits, settings). No access to application data.",
            grants(v, u),
            admin,
            null,
            List.of(Q, A, P, M, S, I)));

    steps.add(
        new InstallScript.Step(
            "Turn on the Performance Schema consumers Argos reads: statement digests (query"
                + " metrics), current statements and waits (sessions and wait groups), recent"
                + " statements (sample statements for plans on MySQL 5.6 and 5.7). Lost at restart:"
                + " see the notes.",
            consumers(v),
            admin,
            null,
            List.of(Q, A, P)));

    if (!aws) {
      steps.add(
          new InstallScript.Step(
              "Create the account that owns the EXPLAIN procedures: it cannot log in, may read"
                  + " (SELECT, SHOW VIEW) only the schemas listed below and run nothing else.",
              explainAccount(v),
              admin,
              null,
              List.of(P)));
    }

    steps.add(
        new InstallScript.Step(
            "Create the EXPLAIN router argos.explain_statement(schema, statement): it runs as the"
                + " monitoring account, accepts one SELECT and calls the procedure of that schema.",
            router(u),
            admin,
            null,
            List.of(P)));

    for (String schema : schemas) {
      steps.add(
          new InstallScript.Step(
              "Create the EXPLAIN procedure of schema "
                  + schema
                  + ": it plans (never runs) one SELECT"
                  + (aws
                      ? " as the master user and refuses statements that name a stored function."
                      : " as argos_explain, which may read this schema and run nothing else.")
                  + " Repeat for each schema whose statements should get plans.",
              schemaProcedure(schema, u, aws, !v.mariadb()),
              admin,
              null,
              List.of(P)));
    }

    StringBuilder meta = new StringBuilder();
    for (String schema : schemas) {
      meta.append("GRANT REFERENCES ON ")
          .append(ident(schema))
          .append(".* TO ")
          .append(u)
          .append(";\n");
    }
    meta.append("-- Optional, index sizes:\nGRANT SELECT ON mysql.innodb_index_stats TO ")
        .append(u)
        .append(";\n");
    steps.add(
        new InstallScript.Step(
            "Show the account the table and index definitions of the application schemas"
                + " (REFERENCES shows definitions in information_schema without access to the"
                + " data; MySQL lists only objects the account has a privilege on). Optional: index"
                + " sizes from mysql.innodb_index_stats.",
            meta.toString(),
            admin,
            null,
            List.of(I)));

    if (aws) {
      steps.add(
          new InstallScript.Step(
              "Optional: keep the consumers on after reboots and failovers (RDS and Aurora reset"
                  + " them and do not take them from the parameter group): an event of the master"
                  + " user turns them on every 10 minutes. Needs event_scheduler = ON in the DB"
                  + " parameter group.",
              consumerEvent(),
              admin,
              null,
              List.of(Q, A, P)));
    }

    notes.add(
        "Replace <password> with a long random password and enter the same password in Argos (it"
            + " is stored encrypted and never shown again). Replace '%' with the Argos server's"
            + " address to accept the account only from there.");
    if (schemas.contains(SCHEMA_PLACEHOLDER)) {
      notes.add(
          "Replace <schema> with each application schema whose statements should get plans and"
              + " index recommendations; repeat the per-schema steps for each.");
    }
    if (aws) {
      notes.add(
          "In the DB "
              + (variant == Variant.AWS_AURORA ? "cluster " : "")
              + "parameter group: performance_schema = 1 (off by default on smaller RDS instance"
              + " classes and without Performance Insights), performance_schema_max_digest_length,"
              + " performance_schema_max_sql_text_length and max_digest_length = 4096 (longer"
              + " statements keep whole texts and get plans). All are static: reboot after"
              + " changing them.");
      notes.add(
          "Add each instance endpoint as its own target (not the cluster or reader endpoint):"
              + " sessions, statements and metrics are per instance.");
    } else {
      notes.add(
          """
          Keep the consumers and text lengths across restarts in the [mysqld] section of my.cnf:
          performance_schema = ON
          performance-schema-consumer-events-statements-current = ON
          performance-schema-consumer-events-statements-history = ON
          performance-schema-consumer-events-waits-current = ON
          performance-schema-consumer-statements-digest = ON
          performance_schema_max_digest_length = 4096
          performance_schema_max_sql_text_length = 4096
          max_digest_length = 4096
          The three lengths take effect after a restart.""");
    }
    if (!v.mariadb() && v.major() >= 8) {
      notes.add(
          "MySQL 8.0 and later create the account with caching_sha2_password: connect Argos with"
              + " TLS (any TLS mode but 'disable'). Argos never asks an unauthenticated server for"
              + " its RSA key over plain TCP.");
    }
    if (!v.mariadb() && !v.atLeast(5, 7, 8)) {
      notes.add(
          "MySQL 5.6 has no max_execution_time: the monitoring statements are bounded only by"
              + " Argos's JDBC timeout (5 seconds).");
    }
    if (v.mariadb()) {
      notes.add(
          "MariaDB is outside the formal support range: the Performance Schema is off by default"
              + " (performance_schema = ON in my.cnf, restart), it has no sample statements per"
              + " digest and its EXPLAIN JSON differs from MySQL's. The collectors report what"
              + " works on the collection status.");
    }
    notes.add(
        "Statements are pasted into the mysql client as they are (DELIMITER is a client command;"
            + " in a tool without it, run each procedure body as one statement).");
    return new InstallScript(steps, notes);
  }

  private static String createAccount(MysqlVersion v, String u) {
    if (!v.mariadb() && !v.atLeast(5, 7, 6)) {
      return "CREATE USER "
          + u
          + " IDENTIFIED BY '<password>';\n"
          + "GRANT USAGE ON *.* TO "
          + u
          + " WITH MAX_USER_CONNECTIONS 3;\n"
          + "-- If the account exists already: SET PASSWORD FOR "
          + u
          + " = PASSWORD('<password>');\n";
    }
    return "CREATE USER "
        + u
        + " IDENTIFIED BY '<password>' WITH MAX_USER_CONNECTIONS 3;\n"
        + "-- If the account exists already: ALTER USER "
        + u
        + " IDENTIFIED BY '<password>' WITH MAX_USER_CONNECTIONS 3;\n";
  }

  private static String grants(MysqlVersion v, String u) {
    String replication =
        v.mariadb() && v.atLeast(10, 5, 2)
            ? "BINLOG MONITOR, REPLICA MONITOR"
            : "REPLICATION CLIENT";
    return "GRANT PROCESS, "
        + replication
        + " ON *.* TO "
        + u
        + ";\n"
        + "GRANT SELECT ON performance_schema.* TO "
        + u
        + ";\n";
  }

  private static String consumers(MysqlVersion v) {
    StringBuilder sb =
        new StringBuilder(
            "UPDATE performance_schema.setup_consumers SET ENABLED = 'YES'\n  WHERE NAME IN (");
    for (int i = 0; i < CONSUMERS.size(); i++) {
      sb.append(i == 0 ? "" : ", ").append('\'').append(CONSUMERS.get(i)).append('\'');
    }
    sb.append(");\n");
    if (!v.mariadb() && v.atLeast(5, 7, 0) && v.major() < 8) {
      sb.append(
          """
          -- MySQL 5.7: metadata lock waits (on by default from 8.0)
          UPDATE performance_schema.setup_instruments SET ENABLED = 'YES', TIMED = 'YES'
            WHERE NAME = 'wait/lock/metadata/sql/mdl';
          """);
    }
    return sb.toString();
  }

  private static String explainAccount(MysqlVersion v) {
    String account = literal(EXPLAIN_ACCOUNT) + "@'localhost'";
    String create;
    if (v.mariadb()) {
      create =
          "CREATE USER IF NOT EXISTS " + account + " IDENTIFIED VIA unix_socket ACCOUNT LOCK;\n";
    } else if (v.atLeast(8, 0, 18)) {
      // The random password is shown once and never used: the account is locked.
      create =
          "CREATE USER IF NOT EXISTS " + account + " IDENTIFIED BY RANDOM PASSWORD ACCOUNT LOCK;\n";
    } else if (v.atLeast(5, 7, 6)) {
      create =
          "CREATE USER IF NOT EXISTS "
              + account
              + " IDENTIFIED WITH mysql_native_password AS"
              + " '*THISISNOTAVALIDPASSWORDTHATCANBEUSEDHERE' ACCOUNT LOCK;\n";
    } else {
      // MySQL 5.6 has no ACCOUNT LOCK: a hash no password matches.
      create =
          "CREATE USER "
              + account
              + " IDENTIFIED BY PASSWORD '*THISISNOTAVALIDPASSWORDTHATCANBEUSEDHERE';\n";
    }
    return create;
  }

  /**
   * Plan JSON version 1 on MySQL 8.3+ (a prepared SET: a plain one would fail when the procedure is
   * made on a server without the variable); 1193 (unknown variable) and 1243 (no such prepared
   * statement) mean an older server and are skipped.
   */
  private static final String JSON_FORMAT_1 =
      """
        BEGIN
          DECLARE CONTINUE HANDLER FOR 1193, 1243 BEGIN END;
          PREPARE argos_explain_format FROM 'SET SESSION explain_json_format_version = 1';
          EXECUTE argos_explain_format;
          DEALLOCATE PREPARE argos_explain_format;
        END;
      """;

  /** The router: invoker's rights, the same checks, then the schema's procedure. */
  static String router(String u) {
    return "CREATE SCHEMA IF NOT EXISTS argos;\n"
        + "DROP PROCEDURE IF EXISTS argos.explain_statement;\n"
        + "DELIMITER $$\n"
        + "CREATE PROCEDURE argos.explain_statement(IN p_schema VARCHAR(64), IN p_statement"
        + " MEDIUMTEXT)\n"
        + "  SQL SECURITY INVOKER\n"
        + "  NOT DETERMINISTIC READS SQL DATA\n"
        + "  COMMENT 'Argos: EXPLAIN FORMAT=JSON of one SELECT in a schema prepared for Argos'\n"
        + "BEGIN\n"
        + checks("p_statement")
        + "  IF NOT EXISTS (SELECT 1 FROM information_schema.ROUTINES\n"
        + "      WHERE ROUTINE_SCHEMA = p_schema AND ROUTINE_NAME = 'explain_statement'\n"
        + "        AND ROUTINE_TYPE = 'PROCEDURE') THEN\n"
        + "    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'argos: the schema has no explain"
        + " procedure';\n"
        + "  END IF;\n"
        + "  SET @argos_explain_statement = p_statement;\n"
        + "  SET @argos_explain_call = CONCAT('CALL `', REPLACE(p_schema, '`', '``'),\n"
        + "    '`.explain_statement(@argos_explain_statement)');\n"
        + "  PREPARE argos_explain_call FROM @argos_explain_call;\n"
        + "  EXECUTE argos_explain_call;\n"
        + "  DEALLOCATE PREPARE argos_explain_call;\n"
        + "  SET @argos_explain_statement = NULL;\n"
        + "  SET @argos_explain_call = NULL;\n"
        + "END$$\n"
        + "DELIMITER ;\n"
        + "GRANT EXECUTE ON PROCEDURE argos.explain_statement TO "
        + u
        + ";\n";
  }

  /** {@link #schemaProcedure(String, String, boolean, boolean)} for MySQL. */
  static String schemaProcedure(String schema, String u, boolean aws) {
    return schemaProcedure(schema, u, aws, true);
  }

  /**
   * One schema's procedure: the checks, no stored function, EXPLAIN as its owner. On MySQL it first
   * asks for the JSON plan format version 1 ({@code explain_json_format_version}, 8.3+: 9.x
   * defaults to version 2, which the plan view does not read); a server without the variable (5.6
   * to 8.2) skips that step, so a procedure made for 8.0 keeps working after an upgrade to 9.x.
   */
  static String schemaProcedure(String schema, String u, boolean aws, boolean mysql) {
    String s = ident(schema);
    String owner = aws ? "CURRENT_USER" : literal(EXPLAIN_ACCOUNT) + "@'localhost'";
    StringBuilder sb = new StringBuilder();
    if (!aws) {
      sb.append("GRANT SELECT, SHOW VIEW ON ")
          .append(s)
          .append(".* TO ")
          .append(literal(EXPLAIN_ACCOUNT))
          .append("@'localhost';\n");
    }
    sb.append("DROP PROCEDURE IF EXISTS ")
        .append(s)
        .append(".explain_statement;\n")
        .append("DELIMITER $$\n")
        .append("CREATE DEFINER = ")
        .append(owner)
        .append(" PROCEDURE ")
        .append(s)
        .append(".explain_statement(IN p_statement MEDIUMTEXT)\n")
        .append("  SQL SECURITY DEFINER\n")
        .append("  NOT DETERMINISTIC READS SQL DATA\n")
        .append("  COMMENT 'Argos: EXPLAIN FORMAT=JSON of one SELECT statement, never executed'\n")
        .append("BEGIN\n")
        .append("  DECLARE v_lock_wait INT DEFAULT @@SESSION.lock_wait_timeout;\n")
        .append("  DECLARE v_flat MEDIUMTEXT;\n")
        .append("  DECLARE EXIT HANDLER FOR SQLEXCEPTION\n")
        .append("  BEGIN\n")
        .append("    SET SESSION lock_wait_timeout = v_lock_wait;\n")
        .append("    RESIGNAL;\n")
        .append("  END;\n")
        .append(checks("p_statement"))
        .append(
            """
              SET v_flat = REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(LOWER(p_statement), ' ', ''),
                CHAR(9), ''), CHAR(10), ''), CHAR(13), ''), '`', '');
            """)
        .append("  IF EXISTS (SELECT 1 FROM information_schema.ROUTINES\n")
        .append("      WHERE ROUTINE_TYPE = 'FUNCTION'\n")
        .append("        AND LOCATE(CONCAT(LOWER(ROUTINE_NAME), '('), v_flat) > 0) THEN\n")
        .append(
            "    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'argos: statements that call stored"
                + " functions are not explained';\n")
        .append("  END IF;\n")
        // A view runs with its definer's rights: a stored function in it (or in a view below it)
        // could be evaluated while the statement is planned (a constant lookup). No views.
        .append("  IF EXISTS (SELECT 1 FROM information_schema.TABLES\n")
        .append("      WHERE TABLE_TYPE = 'VIEW'\n")
        .append("        AND TABLE_SCHEMA NOT IN ('sys', 'mysql', 'information_schema',")
        .append(" 'performance_schema')\n")
        .append(
            "        AND LOWER(REPLACE(p_statement, '`', '')) REGEXP CONCAT('(^|[^a-z0-9_$])',\n")
        .append("          REPLACE(LOWER(TABLE_NAME), '$', '[$]'), '([^a-z0-9_$]|$)')) THEN\n")
        .append(
            "    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'argos: statements that read views are"
                + " not explained';\n")
        .append("  END IF;\n")
        .append(mysql ? JSON_FORMAT_1 : "")
        .append("  SET SESSION lock_wait_timeout = 1;\n")
        .append("  SET @argos_explain_text = CONCAT('EXPLAIN FORMAT=JSON ', p_statement);\n")
        .append("  PREPARE argos_explain_stmt FROM @argos_explain_text;\n")
        .append("  EXECUTE argos_explain_stmt;\n")
        .append("  DEALLOCATE PREPARE argos_explain_stmt;\n")
        .append("  SET @argos_explain_text = NULL;\n")
        .append("  SET SESSION lock_wait_timeout = v_lock_wait;\n")
        .append("END$$\n")
        .append("DELIMITER ;\n");
    if (!aws) {
      sb.append("GRANT EXECUTE ON PROCEDURE ")
          .append(s)
          .append(".explain_statement TO ")
          .append(literal(EXPLAIN_ACCOUNT))
          .append("@'localhost';\n");
    }
    sb.append("GRANT EXECUTE ON PROCEDURE ")
        .append(s)
        .append(".explain_statement TO ")
        .append(u)
        .append(";\n");
    return sb.toString();
  }

  /**
   * The statement checks both procedures share (as {@link MysqlExplainGuard}): one SELECT, at most
   * 16,384 characters, no semicolon, comment, INTO or function with side effects.
   */
  static String checks(String var) {
    return "  IF "
        + var
        + " IS NULL OR CHAR_LENGTH("
        + var
        + ") > 16384\n"
        + "      OR LOWER("
        + var
        + ") NOT REGEXP '^[[:space:](]*select[[:space:]]'\n"
        + "      OR LOCATE(';', "
        + var
        + ") > 0 OR LOCATE('/*', "
        + var
        + ") > 0\n"
        + "      OR LOCATE('#', "
        + var
        + ") > 0 OR LOCATE('--', "
        + var
        + ") > 0\n"
        + "      OR LOWER("
        + var
        + ") REGEXP '(^|[^a-z0-9_$])into([^a-z0-9_$]|$)'\n"
        + "      OR LOWER("
        + var
        + ") REGEXP '(^|[^a-z0-9_$.])("
        + MysqlExplainGuard.SIDE_EFFECT_FUNCTIONS
        + ")[[:space:]]*[(]' THEN\n"
        + "    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'argos: only one plain SELECT statement"
        + " can be explained';\n"
        + "  END IF;\n";
  }

  private static String consumerEvent() {
    StringBuilder in = new StringBuilder();
    for (int i = 0; i < CONSUMERS.size(); i++) {
      in.append(i == 0 ? "" : ", ").append('\'').append(CONSUMERS.get(i)).append('\'');
    }
    return "CREATE SCHEMA IF NOT EXISTS argos;\n"
        + "CREATE EVENT IF NOT EXISTS argos.enable_consumers\n"
        + "  ON SCHEDULE EVERY 10 MINUTE\n"
        + "  COMMENT 'Argos: keep the Performance Schema consumers on'\n"
        + "  DO UPDATE performance_schema.setup_consumers SET ENABLED = 'YES'\n"
        + "    WHERE NAME IN ("
        + in
        + ") AND ENABLED = 'NO';\n";
  }

  /** A MySQL string literal. */
  static String literal(String s) {
    return "'" + s.replace("\\", "\\\\").replace("'", "''") + "'";
  }

  /** A MySQL identifier (the placeholder stays readable). */
  static String ident(String s) {
    if (s.equals(SCHEMA_PLACEHOLDER)) {
      return "`" + s + "`";
    }
    return "`" + s.replace("`", "``") + "`";
  }
}
