/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.InstallSqlProvider;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The PostgreSQL setup SQL (docs/21 sections 3.3, 5.1 and 5.4) for self-hosted servers, AWS RDS and
 * Aurora, PostgreSQL 9.6 to 18. Least privilege: a login account that can only read statistics
 * ({@code pg_monitor}; on 9.6, which has no {@code pg_monitor}, two read-only wrapper functions),
 * with its server-side limits on the role itself (statement and lock timeouts, idle-in-transaction
 * timeout, read-only transactions, a connection limit), {@code pg_stat_statements} in the database
 * Argos connects to, and the EXPLAIN function owned by a separate role that cannot log in. Argos
 * shows this script; it never runs it.
 *
 * <p>What each grant opens: {@code pg_monitor} (= {@code pg_read_all_stats} + {@code
 * pg_read_all_settings} + {@code pg_stat_scan_tables}) lets the account read every session's
 * current statement and every statement's statistics, including other users' SQL texts (Argos masks
 * literals before it keeps anything), and every setting; without it the account sees only its own
 * sessions and statements. {@code argos_explain} can read tables (to plan statements) but cannot
 * log in; it is reachable only through {@code argos.explain_statement}, which plans (never runs)
 * one plain SELECT in a read-only transaction and refuses statements with user functions,
 * operators, views over user functions, row security or user casts.
 */
public final class PostgresInstallSql implements InstallSqlProvider {

  /** The role that owns the EXPLAIN function. */
  public static final String EXPLAIN_ROLE = "argos_explain";

  /** The newest version the script is written for when the server's is not known. */
  public static final int NEWEST = 18;

  /** The item ids, for {@code requiredFor}. */
  private static final String Q = PostgresQueryMetricsItem.ID;

  private static final String A = PostgresActivityItem.ID;
  private static final String P = PostgresPlansItem.ID;
  private static final String M = PostgresMetricsItem.ID;
  private static final String S = PostgresSettingsItem.ID;
  private static final String I = PostgresIndexesItem.ID;

  /**
   * The EXPLAIN function (docs/21 section 3.1): plans one statement with {@code EXPLAIN (FORMAT
   * JSON)} ({@code GENERIC_PLAN} on 16+, so normalized texts with {@code $n} plan as they are), as
   * its owner {@value #EXPLAIN_ROLE}, with a fixed search_path, a short lock timeout and statement
   * timeout. It reads the statement like the PostgreSQL lexer (string literals, dollar quotes,
   * comments, quoted identifiers) and refuses (SQLSTATE P0001, message {@code argos: refused
   * (<reason>)}, never the statement): longer than 32,768 characters, more than one statement, not
   * a plain SELECT/WITH/VALUES or one with INSERT/UPDATE/DELETE/MERGE/INTO, any non-extension
   * function or operator outside pg_catalog named in it (the planner folds immutable and stable
   * functions while planning, so they would run as the owner), a view over such a function or a
   * table with row security reached through it, any user-defined cast in the database, and a
   * session without standard_conforming_strings (the lexer would read literals differently).
   */
  static final String EXPLAIN_FUNCTION =
      """
      CREATE OR REPLACE FUNCTION argos.explain_statement(query_text text)
        RETURNS json
        LANGUAGE plpgsql
        VOLATILE
        STRICT
        SECURITY DEFINER
        SET search_path = public, pg_temp
        SET lock_timeout = '100ms'
        SET statement_timeout = '2s'
      AS $argos$
      DECLARE
        v_chars text[];
        v_n integer;
        v_i integer := 1;
        v_j integer;
        v_k integer;
        v_depth integer;
        v_c text;
        v_tag text;
        v_escapes boolean;
        v_semicolon integer := 0;
        v_cleaned text;
        v_tokens text[];
        v_sys oid[];
        v_plan json;
      BEGIN
        IF pg_catalog.length(query_text) > 32768 THEN
          RAISE EXCEPTION 'argos: refused (too_long)';
        END IF;
        IF pg_catalog.current_setting('standard_conforming_strings') <> 'on' THEN
          RAISE EXCEPTION 'argos: refused (standard_conforming_strings_off)';
        END IF;
        v_chars := pg_catalog.regexp_split_to_array(query_text, '');
        v_n := coalesce(pg_catalog.array_length(v_chars, 1), 0);
        WHILE v_i <= v_n LOOP
          v_c := v_chars[v_i];
          IF v_semicolon > 0 AND v_c !~ '^[[:space:];]$' THEN
            RAISE EXCEPTION 'argos: refused (multiple_statements)';
          END IF;
          IF v_c = '-' AND v_i < v_n AND v_chars[v_i + 1] = '-' THEN
            v_j := v_i;
            WHILE v_j <= v_n AND v_chars[v_j] <> E'\\n' LOOP
              v_chars[v_j] := ' ';
              v_j := v_j + 1;
            END LOOP;
            v_i := v_j;
          ELSIF v_c = '/' AND v_i < v_n AND v_chars[v_i + 1] = '*' THEN
            v_depth := 1;
            v_chars[v_i] := ' ';
            v_chars[v_i + 1] := ' ';
            v_j := v_i + 2;
            WHILE v_j <= v_n AND v_depth > 0 LOOP
              IF v_chars[v_j] = '/' AND v_j < v_n AND v_chars[v_j + 1] = '*' THEN
                v_depth := v_depth + 1;
                v_chars[v_j] := ' ';
                v_chars[v_j + 1] := ' ';
                v_j := v_j + 2;
              ELSIF v_chars[v_j] = '*' AND v_j < v_n AND v_chars[v_j + 1] = '/' THEN
                v_depth := v_depth - 1;
                v_chars[v_j] := ' ';
                v_chars[v_j + 1] := ' ';
                v_j := v_j + 2;
              ELSE
                v_chars[v_j] := ' ';
                v_j := v_j + 1;
              END IF;
            END LOOP;
            IF v_depth > 0 THEN
              RAISE EXCEPTION 'argos: refused (unterminated)';
            END IF;
            v_i := v_j;
          ELSIF v_c = '''' THEN
            v_escapes := v_i > 1 AND v_chars[v_i - 1] IN ('E', 'e')
              AND (v_i = 2 OR v_chars[v_i - 2] !~ '^[[:alnum:]_$]$');
            v_j := v_i + 1;
            LOOP
              IF v_j > v_n THEN
                RAISE EXCEPTION 'argos: refused (unterminated)';
              END IF;
              IF v_escapes AND v_chars[v_j] = E'\\\\' THEN
                v_chars[v_j] := ' ';
                IF v_j < v_n THEN
                  v_chars[v_j + 1] := ' ';
                END IF;
                v_j := v_j + 2;
                CONTINUE;
              END IF;
              IF v_chars[v_j] = '''' THEN
                IF v_j < v_n AND v_chars[v_j + 1] = '''' THEN
                  v_chars[v_j] := ' ';
                  v_chars[v_j + 1] := ' ';
                  v_j := v_j + 2;
                  CONTINUE;
                END IF;
                EXIT;
              END IF;
              v_chars[v_j] := ' ';
              v_j := v_j + 1;
            END LOOP;
            v_i := v_j + 1;
          ELSIF v_c = '"' THEN
            v_j := v_i + 1;
            LOOP
              IF v_j > v_n THEN
                RAISE EXCEPTION 'argos: refused (unterminated)';
              END IF;
              IF v_chars[v_j] = '"' THEN
                IF v_j < v_n AND v_chars[v_j + 1] = '"' THEN
                  v_j := v_j + 2;
                  CONTINUE;
                END IF;
                EXIT;
              END IF;
              v_j := v_j + 1;
            END LOOP;
            v_i := v_j + 1;
          ELSIF v_c = '$' AND (v_i = 1 OR v_chars[v_i - 1] !~ '^[[:alnum:]_$]$')
              AND v_i < v_n AND v_chars[v_i + 1] !~ '^[0-9]$' THEN
            v_j := v_i + 1;
            WHILE v_j <= v_n AND v_chars[v_j] ~ '^[[:alnum:]_]$' LOOP
              v_j := v_j + 1;
            END LOOP;
            IF v_j <= v_n AND v_chars[v_j] = '$' THEN
              v_tag := pg_catalog.array_to_string(v_chars[v_i:v_j], '');
              v_k := pg_catalog.strpos(pg_catalog.array_to_string(v_chars[v_j + 1:v_n], ''), v_tag);
              IF v_k = 0 THEN
                RAISE EXCEPTION 'argos: refused (unterminated)';
              END IF;
              FOR v_depth IN v_i .. v_j + v_k + pg_catalog.length(v_tag) - 1 LOOP
                v_chars[v_depth] := ' ';
              END LOOP;
              v_i := v_j + v_k + pg_catalog.length(v_tag);
            ELSE
              v_i := v_i + 1;
            END IF;
          ELSIF v_c = ';' THEN
            IF v_semicolon = 0 THEN
              v_semicolon := v_i;
            END IF;
            v_i := v_i + 1;
          ELSE
            v_i := v_i + 1;
          END IF;
        END LOOP;
        IF v_semicolon > 0 THEN
          query_text := pg_catalog.left(query_text, v_semicolon - 1);
          v_chars := v_chars[1:v_semicolon - 1];
        END IF;
        v_cleaned := pg_catalog.array_to_string(v_chars, '');
        SELECT pg_catalog.array_agg(CASE WHEN pg_catalog.left(m.t[1], 1) = '"'
                 THEN pg_catalog.replace(
                        pg_catalog.substr(m.t[1], 2, pg_catalog.length(m.t[1]) - 2), '""', '"')
                 ELSE pg_catalog.lower(m.t[1]) END ORDER BY m.n)
          INTO v_tokens
          FROM pg_catalog.regexp_matches(v_cleaned,
                 '("([^"]|"")+"|[[:alpha:]_][[:alnum:]_$]*)', 'g') WITH ORDINALITY AS m(t, n);
        IF v_tokens IS NULL OR v_tokens[1] NOT IN ('select', 'with', 'values') THEN
          RAISE EXCEPTION 'argos: refused (not_select)';
        END IF;
        IF v_tokens OPERATOR(pg_catalog.&&) ARRAY['insert', 'delete', 'merge', 'into'] THEN
          RAISE EXCEPTION 'argos: refused (not_select)';
        END IF;
        -- SELECT ... FOR [NO KEY] UPDATE stays a query (EXPLAIN locks no rows); any other UPDATE not.
        IF EXISTS (SELECT 1 FROM pg_catalog.generate_subscripts(v_tokens, 1) AS g(i)
                   WHERE v_tokens[g.i] = 'update'
                     AND (g.i = 1 OR v_tokens[g.i - 1] NOT IN ('for', 'key'))) THEN
          RAISE EXCEPTION 'argos: refused (not_select)';
        END IF;
        v_sys := ARRAY['pg_catalog'::pg_catalog.regnamespace::oid,
                       'information_schema'::pg_catalog.regnamespace::oid];
        IF EXISTS (
          SELECT 1 FROM pg_catalog.pg_proc p
          WHERE p.proname::text = ANY (v_tokens) AND p.pronamespace <> ALL (v_sys)
            AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend x
                            WHERE x.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                              AND x.objid = p.oid AND x.deptype = 'e')) THEN
          RAISE EXCEPTION 'argos: refused (user_function)';
        END IF;
        IF EXISTS (
          SELECT 1 FROM pg_catalog.pg_operator o
          WHERE o.oprnamespace <> ALL (v_sys)
            AND pg_catalog.strpos(v_cleaned, o.oprname::text) > 0
            AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend x
                            WHERE x.classid = 'pg_catalog.pg_operator'::pg_catalog.regclass
                              AND x.objid = o.oid AND x.deptype = 'e')) THEN
          RAISE EXCEPTION 'argos: refused (user_operator)';
        END IF;
        -- The relations the statement names, the relations their views read and their partitions
        -- and children: the planner folds the expressions of their indexes, constraints, partition
        -- keys and view rules, so none may use a user function; row security is refused too.
        IF EXISTS (
          WITH RECURSIVE edges(parent, child) AS (
            SELECT w.ev_class, x.refobjid FROM pg_catalog.pg_rewrite w
              JOIN pg_catalog.pg_depend x
                ON x.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND x.objid = w.oid
               AND x.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
               AND x.refobjid <> w.ev_class
            UNION ALL
            SELECT i.inhparent, i.inhrelid FROM pg_catalog.pg_inherits i
          ), reached(relid) AS (
            SELECT t.oid FROM pg_catalog.pg_class t
            WHERE t.relname::text = ANY (v_tokens) AND t.relnamespace <> ALL (v_sys)
            UNION
            SELECT e.child FROM reached JOIN edges e ON e.parent = reached.relid
          ), objects(classid, objid) AS (
            SELECT 'pg_catalog.pg_class'::pg_catalog.regclass::oid, r.relid FROM reached r
            UNION ALL
            SELECT 'pg_catalog.pg_class'::pg_catalog.regclass::oid, i.indexrelid
              FROM reached r JOIN pg_catalog.pg_index i ON i.indrelid = r.relid
            UNION ALL
            SELECT 'pg_catalog.pg_constraint'::pg_catalog.regclass::oid, c.oid
              FROM reached r JOIN pg_catalog.pg_constraint c ON c.conrelid = r.relid
            UNION ALL
            SELECT 'pg_catalog.pg_rewrite'::pg_catalog.regclass::oid, w.oid
              FROM reached r JOIN pg_catalog.pg_rewrite w ON w.ev_class = r.relid
          )
          SELECT 1 FROM objects o
            JOIN pg_catalog.pg_depend x
              ON x.classid = o.classid AND x.objid = o.objid
             AND x.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
            JOIN pg_catalog.pg_proc p ON p.oid = x.refobjid
          WHERE p.pronamespace <> ALL (v_sys)
            AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                            WHERE e.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                              AND e.objid = p.oid AND e.deptype = 'e')
          UNION ALL
          SELECT 1 FROM reached r JOIN pg_catalog.pg_class t ON t.oid = r.relid
          WHERE t.relrowsecurity) THEN
          RAISE EXCEPTION 'argos: refused (view_or_row_security)';
        END IF;
        -- User casts and range type functions can run on any statement (literals, estimates).
        IF EXISTS (
          SELECT 1 FROM pg_catalog.pg_proc p
          WHERE p.pronamespace <> ALL (v_sys)
            AND (p.oid IN (SELECT k.castfunc FROM pg_catalog.pg_cast k)
                 OR p.oid IN (SELECT g.rngcanonical::oid FROM pg_catalog.pg_range g)
                 OR p.oid IN (SELECT g.rngsubdiff::oid FROM pg_catalog.pg_range g))
            AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend x
                            WHERE x.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                              AND x.objid = p.oid AND x.deptype = 'e')) THEN
          RAISE EXCEPTION 'argos: refused (user_cast)';
        END IF;
        IF pg_catalog.current_setting('server_version_num')::integer >= 160000 THEN
          EXECUTE pg_catalog.concat('EXPLAIN (GENERIC_PLAN, FORMAT JSON) ', query_text)
            INTO v_plan;
        ELSE
          EXECUTE pg_catalog.concat('EXPLAIN (FORMAT JSON) ', query_text) INTO v_plan;
        END IF;
        RETURN v_plan;
      END
      $argos$;
      """;

  @Override
  public DatabaseIdentity.Vendor vendor() {
    return DatabaseIdentity.Vendor.POSTGRESQL;
  }

  @Override
  public InstallScript script(
      Variant variant, @Nullable String serverVersion, String username, List<String> databases) {
    int major = major(serverVersion);
    boolean aws = variant.aws();
    String u = PostgresHints.ident(username);
    String admin =
        aws ? "the master user (member of rds_superuser)" : "a superuser (for example postgres)";
    List<InstallScript.Step> steps = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    List<String> all = List.of(ConnectionItem.ID, Q, A, P, M, S, I);

    steps.add(
        new InstallScript.Step(
            "Create the read-only monitoring account; its limits are set on the role itself so"
                + " they hold even if a client forgets them (5 s statement timeout, 100 ms lock"
                + " timeout, 30 s idle-in-transaction timeout, read-only transactions, at most 5"
                + " connections).",
            "CREATE ROLE "
                + u
                + " WITH LOGIN PASSWORD '<password>'\n"
                + "  NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION CONNECTION LIMIT 5;\n"
                + "-- If the account exists already: ALTER ROLE "
                + u
                + " WITH LOGIN PASSWORD '<password>';\n"
                + "ALTER ROLE "
                + u
                + " SET statement_timeout = '5s';\n"
                + "ALTER ROLE "
                + u
                + " SET lock_timeout = '100ms';\n"
                + "ALTER ROLE "
                + u
                + " SET idle_in_transaction_session_timeout = '30s';\n"
                + "ALTER ROLE "
                + u
                + " SET default_transaction_read_only = on;\n",
            admin,
            null,
            all));

    if (major >= 10) {
      steps.add(
          new InstallScript.Step(
              "Let the account read every session, statement statistic and setting (pg_monitor;"
                  + " it also shows other users' statement texts, which Argos masks before it"
                  + " keeps them). Without it the account sees only its own sessions.",
              "GRANT pg_monitor TO " + u + ";\n",
              admin,
              null,
              List.of(Q, A, P, M, S)));
    }

    if (!aws) {
      steps.add(
          new InstallScript.Step(
              "Keep up to 4096 bytes of each running statement (the default 1024 cuts longer"
                  + " statements, which then get no plan). Takes effect after a restart.",
              "ALTER SYSTEM SET track_activity_query_size = 4096;\n",
              admin,
              null,
              List.of(A, P)));
    }

    List<String> dbs = databases == null || databases.isEmpty() ? List.of() : databases;
    List<String> targets = dbs.isEmpty() ? java.util.Collections.singletonList(null) : dbs;
    for (String db : targets) {
      String where = db == null ? "the database Argos connects to" : "database " + db;
      steps.add(
          new InstallScript.Step(
              "Allow the account to connect and create pg_stat_statements in "
                  + where
                  + " (its statistics cover every database of the server).",
              connect(db, u) + "CREATE EXTENSION IF NOT EXISTS pg_stat_statements;\n",
              admin,
              db,
              major >= 16 ? List.of(Q, P) : List.of(Q)));
      if (major < 10) {
        steps.add(
            new InstallScript.Step(
                "PostgreSQL 9.6 has no pg_monitor: these functions, owned by "
                    + (aws ? "the master user" : "the superuser")
                    + " and callable only by the account, show it every session and statement"
                    + " statistic (read-only).",
                wrappers96(u),
                admin,
                db,
                List.of(Q, A, P)));
      }
    }

    steps.add(
        new InstallScript.Step(
            "Create the role that owns the EXPLAIN function: it cannot log in and can only read"
                + " tables (EXPLAIN needs SELECT on them); nobody can use it except through the"
                + " function.",
            explainRole(major),
            admin,
            null,
            List.of(P)));

    for (String db : targets) {
      String where = db == null ? "the database Argos connects to" : "database " + db;
      steps.add(
          new InstallScript.Step(
              "Create the EXPLAIN function in "
                  + where
                  + ": it plans (never runs) one SELECT as argos_explain, refuses statements that"
                  + " could run user code while planning, and only the account may call it.",
              explainFunction(u, aws, major),
              admin,
              db,
              List.of(P)));
    }

    notes.add(
        "Replace <password> with a long random password and enter the same password in Argos (it"
            + " is stored encrypted and never shown again).");
    if (aws) {
      notes.add(
          "In the DB "
              + (variant == Variant.AWS_AURORA ? "cluster " : "")
              + "parameter group: shared_preload_libraries must contain pg_stat_statements (the"
              + " default group of recent versions has it) and track_activity_query_size should be"
              + " 4096. Both are static: reboot after changing them.");
    } else {
      notes.add(
          "pg_stat_statements must be in shared_preload_libraries: add it in postgresql.conf"
              + " keeping the libraries already listed (SHOW shared_preload_libraries;), then"
              + " restart PostgreSQL. The ALTER SYSTEM of track_activity_query_size takes effect"
              + " with the same restart.");
    }
    notes.add(
        "Optional: track_io_timing = on adds block read and write times to the statement"
            + " statistics (measure the clock overhead first with pg_test_timing).");
    notes.add(
        "pg_stat_statements keeps pg_stat_statements.max statements (default 5000); if Argos"
            + " reports evictions, raise it to 10000 (restart).");
    notes.add(
        "Plans are collected for statements of the database Argos connects to: set the target's"
            + " initial database to the application's database and create the EXPLAIN function"
            + " there. Unqualified table names are resolved in schema public.");
    if (major < 14) {
      notes.add(
          "Before PostgreSQL 14 there is no pg_read_all_data: grant argos_explain SELECT on each"
              + " application schema (the step does public); tables created later need the grant"
              + " again, or ALTER DEFAULT PRIVILEGES FOR ROLE <table owner> IN SCHEMA <schema>"
              + " GRANT SELECT ON TABLES TO argos_explain;");
    }
    if (major < 16) {
      notes.add(
          "Before PostgreSQL 16 there is no EXPLAIN (GENERIC_PLAN): plans come from the running"
              + " statements of sessions (with their literals), not from the normalized texts.");
    }
    if (major < 10) {
      notes.add(
          "PostgreSQL 9.6: per-standby replication lag needs a superuser (other accounts see only"
              + " the process id) and superuser-only settings are not shown."
              + (aws ? " AWS ended standard support for 9.6." : ""));
    }
    if (variant == Variant.AWS_AURORA) {
      notes.add(
          "Aurora: register each instance endpoint (not the cluster or reader endpoint). Replica"
              + " lag comes from aurora_replica_status(); pg_stat_replication is not used.");
    }
    if (serverVersion == null) {
      notes.add(
          "Written for PostgreSQL "
              + NEWEST
              + " (the server version is not known yet). Before 10: no pg_monitor (use the 9.6"
              + " functions); before 14: per-schema grants for argos_explain.");
    }
    return new InstallScript(steps, notes);
  }

  /** The major version of {@code major.minor} (9.6 is 9), or the newest for null. */
  static int major(@Nullable String serverVersion) {
    if (serverVersion == null || serverVersion.isBlank()) {
      return NEWEST;
    }
    try {
      return Integer.parseInt(serverVersion.strip().split("\\.", -1)[0]);
    } catch (NumberFormatException e) {
      return NEWEST;
    }
  }

  private static String connect(@Nullable String db, String u) {
    if (db == null) {
      return "DO $$ BEGIN\n"
          + "  EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), '"
          + u.replace("'", "''").replace("\"", "")
          + "');\n"
          + "END $$;\n";
    }
    return "GRANT CONNECT ON DATABASE " + PostgresHints.ident(db) + " TO " + u + ";\n";
  }

  private static String wrappers96(String u) {
    return "CREATE SCHEMA IF NOT EXISTS argos;\n"
        + "REVOKE ALL ON SCHEMA argos FROM PUBLIC;\n"
        + "GRANT USAGE ON SCHEMA argos TO "
        + u
        + ";\n"
        + "CREATE OR REPLACE FUNCTION argos.pg_stat_activity()\n"
        + "  RETURNS SETOF pg_catalog.pg_stat_activity\n"
        + "  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp\n"
        + "  AS $$ SELECT * FROM pg_catalog.pg_stat_activity $$;\n"
        + "CREATE OR REPLACE FUNCTION argos.pg_stat_statements(showtext boolean)\n"
        + "  RETURNS SETOF public.pg_stat_statements\n"
        + "  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp\n"
        + "  AS $$ SELECT * FROM public.pg_stat_statements(showtext) $$;\n"
        + "REVOKE ALL ON FUNCTION argos.pg_stat_activity() FROM PUBLIC;\n"
        + "REVOKE ALL ON FUNCTION argos.pg_stat_statements(boolean) FROM PUBLIC;\n"
        + "GRANT EXECUTE ON FUNCTION argos.pg_stat_activity() TO "
        + u
        + ";\n"
        + "GRANT EXECUTE ON FUNCTION argos.pg_stat_statements(boolean) TO "
        + u
        + ";\n";
  }

  private static String explainRole(int major) {
    StringBuilder sb = new StringBuilder();
    sb.append("DO $$ BEGIN\n")
        .append("  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '")
        .append(EXPLAIN_ROLE)
        .append("') THEN\n")
        .append("    CREATE ROLE ")
        .append(EXPLAIN_ROLE)
        .append(" NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;\n")
        .append("  END IF;\n")
        .append("END $$;\n");
    if (major >= 14) {
      sb.append("GRANT pg_read_all_data TO ").append(EXPLAIN_ROLE).append(";\n");
    }
    return sb.toString();
  }

  private static String explainFunction(String u, boolean aws, int major) {
    StringBuilder sb = new StringBuilder();
    if (major < 14) {
      sb.append("-- Before 14: SELECT on the application's tables (repeat for each schema).\n")
          .append("GRANT USAGE ON SCHEMA public TO ")
          .append(EXPLAIN_ROLE)
          .append(";\n")
          .append("GRANT SELECT ON ALL TABLES IN SCHEMA public TO ")
          .append(EXPLAIN_ROLE)
          .append(";\n");
    }
    sb.append("CREATE SCHEMA IF NOT EXISTS argos;\n")
        .append("REVOKE ALL ON SCHEMA argos FROM PUBLIC;\n")
        .append("GRANT USAGE ON SCHEMA argos TO ")
        .append(u)
        .append(";\n");
    if (aws) {
      // The master user is no superuser: it must be a member of a role to give it ownership.
      sb.append("GRANT ").append(EXPLAIN_ROLE).append(" TO CURRENT_USER;\n");
    }
    sb.append(EXPLAIN_FUNCTION)
        .append("ALTER FUNCTION argos.explain_statement(text) OWNER TO ")
        .append(EXPLAIN_ROLE)
        .append(";\n")
        .append("REVOKE ALL ON FUNCTION argos.explain_statement(text) FROM PUBLIC;\n")
        .append("GRANT EXECUTE ON FUNCTION argos.explain_statement(text) TO ")
        .append(u)
        .append(";\n");
    if (aws) {
      sb.append("REVOKE ").append(EXPLAIN_ROLE).append(" FROM CURRENT_USER;\n");
    }
    return sb.toString();
  }
}
