/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The reason codes of the integrations runner and the connection test (ADR-0011 C-295 (4)), each
 * with the fix hint the API returns in English. The UI shows its own translation of the code
 * ({@code integrations:reason.<code>}) and falls back to the hint. Codes are a closed list: a test
 * fixes it, and the UI has a translation for each.
 */
public final class Reasons {
  private Reasons() {}

  public static final String DRIVER_MISSING = "driver_missing";
  public static final String DRIVER_LOAD_FAILED = "driver_load_failed";
  public static final String DRIVER_INSECURE = "driver_insecure";
  public static final String DRIVER_INCOMPATIBLE = "driver_incompatible";
  public static final String DRIVER_UNSUPPORTED = "driver_unsupported";
  public static final String SECRET_UNAVAILABLE = "secret_unavailable";
  public static final String DNS_FAILED = "dns_failed";
  public static final String CONNECT_REFUSED = "connect_refused";
  public static final String CONNECT_TIMEOUT = "connect_timeout";
  public static final String NETWORK_ERROR = "network_error";
  public static final String AUTH_FAILED = "auth_failed";
  public static final String ACCOUNT_LOCKED = "account_locked";
  public static final String DATABASE_NOT_FOUND = "database_not_found";
  public static final String SERVICE_NOT_FOUND = "service_not_found";
  public static final String TLS_VERIFICATION_FAILED = "tls_verification_failed";
  public static final String TLS_UNSUPPORTED = "tls_unsupported";
  public static final String TLS_REQUIRED = "tls_required";
  public static final String TLS_FAILED = "tls_failed";
  public static final String TOO_MANY_CONNECTIONS = "too_many_connections";
  public static final String SERVER_UNAVAILABLE = "server_unavailable";
  public static final String PRIVILEGE_MISSING = "privilege_missing";
  public static final String QUERY_TIMEOUT = "query_timeout";
  public static final String VERSION_QUERY_FAILED = "version_query_failed";
  public static final String VERSION_UNSUPPORTED = "version_unsupported";
  public static final String SESSION_SETTINGS_PARTIAL = "session_settings_partial";
  public static final String NOT_CONNECTED = "not_connected";
  public static final String PENDING = "pending";
  public static final String TARGET_DISABLED = "target_disabled";
  public static final String RUNNER_DISABLED = "runner_disabled";
  public static final String BUDGET_EXCEEDED = "budget_exceeded";
  public static final String UNKNOWN_ERROR = "unknown_error";

  // Database Monitoring collectors (docs/21 section 5.2, C-306): engine-neutral codes.
  public static final String COLLECTION_THROTTLED = "collection_throttled";
  public static final String QUERY_STATS_TRUNCATED = "query_stats_truncated";
  public static final String METRICS_PARTIAL = "metrics_partial";

  // PostgreSQL collector (DBM-PG lane).
  public static final String PG_STAT_STATEMENTS_MISSING = "pg_stat_statements_missing";
  public static final String PG_STAT_STATEMENTS_NOT_LOADED = "pg_stat_statements_not_loaded";
  public static final String PG_STAT_STATEMENTS_NOT_IN_PATH = "pg_stat_statements_not_in_path";
  public static final String PG_STAT_STATEMENTS_UNTRUSTED = "pg_stat_statements_untrusted";
  public static final String PG_STAT_STATEMENTS_EVICTING = "pg_stat_statements_evicting";
  public static final String PG_MONITOR_MISSING = "pg_monitor_missing";
  public static final String PG_QUERY_SIZE_SMALL = "pg_query_size_small";
  public static final String PG_EXPLAIN_FUNCTION_MISSING = "pg_explain_function_missing";
  public static final String PG_EXPLAIN_FUNCTION_UNSAFE = "pg_explain_function_unsafe";

  // SQL Server and Oracle collectors (DBM-MSSQL-ORACLE lane).
  public static final String SQLSERVER_SERVER_STATE_MISSING = "sqlserver_server_state_missing";
  public static final String SQLSERVER_DEFINITION_MISSING = "sqlserver_definition_missing";
  public static final String SQLSERVER_XE_SESSION_MISSING = "sqlserver_xe_session_missing";
  public static final String ORACLE_VIEW_ACCESS_MISSING = "oracle_view_access_missing";
  public static final String ORACLE_TIMED_STATISTICS_OFF = "oracle_timed_statistics_off";
  public static final String ORACLE_INDEX_SCOPE_LIMITED = "oracle_index_scope_limited";

  // MySQL collector (DBM-MYSQL lane).
  public static final String MYSQL_PERFORMANCE_SCHEMA_OFF = "mysql_performance_schema_off";
  public static final String MYSQL_CONSUMER_DISABLED = "mysql_consumer_disabled";
  public static final String MYSQL_PROCESS_MISSING = "mysql_process_missing";
  public static final String MYSQL_DIGEST_TABLE_FULL = "mysql_digest_table_full";
  public static final String MYSQL_EXPLAIN_PROCEDURE_MISSING = "mysql_explain_procedure_missing";
  public static final String MYSQL_TEXT_LENGTH_SHORT = "mysql_text_length_short";
  public static final String MYSQL_METADATA_HIDDEN = "mysql_metadata_hidden";

  /** Every code with its hint, in display order. */
  public static final Map<String, String> HINTS = hints();

  /** The hint of a code (the unknown error's hint for a code outside the list). */
  public static String hint(String code) {
    String h = HINTS.get(code);
    return h == null ? HINTS.get(UNKNOWN_ERROR) : h;
  }

  private static Map<String, String> hints() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put(
        DRIVER_MISSING,
        "Argos does not ship this vendor's JDBC driver. Put the driver jar (MySQL Connector/J, or"
            + " Oracle ojdbc11 with orai18n) into the server's driver directory; the drivers panel"
            + " shows the directory and what was found.");
    m.put(
        DRIVER_LOAD_FAILED,
        "The driver jar could not be loaded. Check that it is a complete, readable jar of a"
            + " supported driver version.");
    m.put(
        DRIVER_INSECURE,
        "The driver jar or its directory can be changed by other users of the server host. Make"
            + " them writable by their owner only.");
    m.put(
        DRIVER_INCOMPATIBLE,
        "The driver cannot talk to this server version (for example ojdbc 23 with Oracle 11g, or"
            + " Connector/J 9 with MySQL 5.6). Put a driver of a matching line into the driver"
            + " directory (ojdbc8 19.x, Connector/J 8.0) and select it, or leave the selection on"
            + " automatic.");
    m.put(
        DRIVER_UNSUPPORTED,
        "Connected, but the selected driver does not support this server version. Select a driver"
            + " that supports it, or leave the selection on automatic.");
    m.put(
        SECRET_UNAVAILABLE,
        "The stored password cannot be decrypted. Check the server's master key"
            + " (argos.master-key-file), then enter the password again.");
    m.put(
        DNS_FAILED,
        "The host name does not resolve from the Argos server. Check the name, or use the IP"
            + " address.");
    m.put(
        CONNECT_REFUSED,
        "Nothing accepts connections at this host and port. Check the port, that the database"
            + " listens on the network, and the firewalls between Argos and the database.");
    m.put(
        CONNECT_TIMEOUT,
        "The database did not answer in time. Check the network path and the firewalls between"
            + " Argos and the database.");
    m.put(
        NETWORK_ERROR,
        "The connection broke. Check the network path and the database server's log.");
    m.put(
        AUTH_FAILED,
        "The database refused the user name or password. Check the monitoring account and enter"
            + " the password again.");
    m.put(
        ACCOUNT_LOCKED,
        "The monitoring account is locked or its password expired. Ask the database administrator"
            + " to unlock it or set a new password.");
    m.put(
        DATABASE_NOT_FOUND,
        "The initial database does not exist, or the account may not open it. Check the database"
            + " name and the account's access.");
    m.put(
        SERVICE_NOT_FOUND,
        "The Oracle listener does not know this service name. Use the service name (not the SID),"
            + " as listed by lsnrctl services.");
    m.put(
        TLS_VERIFICATION_FAILED,
        "The database's certificate is not trusted or does not match the host name. Add its CA to"
            + " the trust store of the Argos server, connect by the name in the certificate, or"
            + " choose TLS without verification (encrypted, not authenticated).");
    m.put(
        TLS_UNSUPPORTED,
        "The database does not accept TLS connections. Enable TLS on the database, or choose TLS"
            + " mode 'disable' (not recommended: the password travels in clear text).");
    m.put(
        TLS_REQUIRED,
        "The database accepts only encrypted connections. Choose a TLS mode other than"
            + " 'disable'.");
    m.put(
        TLS_FAILED,
        "The TLS handshake failed (no common protocol version or cipher). Check the database's"
            + " TLS settings; Argos needs TLS 1.2 or later (SQL Server 2012 and 2014 need their TLS 1.2"
            + " update).");
    m.put(
        TOO_MANY_CONNECTIONS,
        "The database has no free connection slot. Raise its connection limit or reserve a slot"
            + " for the monitoring account.");
    m.put(
        SERVER_UNAVAILABLE,
        "The database refused the session (starting up, shutting down or in recovery). It is"
            + " retried with a growing delay.");
    m.put(
        PRIVILEGE_MISSING,
        "The monitoring account lacks a privilege this item needs. Run the setup statements for"
            + " this vendor (Database monitoring setup guide).");
    m.put(
        QUERY_TIMEOUT,
        "A monitoring query exceeded its time limit. The database may be overloaded; the item is"
            + " retried at its next interval.");
    m.put(
        VERSION_QUERY_FAILED,
        "Connected, but the server version could not be read; the driver's value is shown.");
    m.put(
        VERSION_UNSUPPORTED,
        "This server version is older than the versions Argos supports (PostgreSQL 9.6, MySQL 5.6,"
            + " SQL Server 2012, Oracle 11g). Collection may be incomplete.");
    m.put(
        SESSION_SETTINGS_PARTIAL,
        "Some session limits (statement or lock timeout) could not be set. Set them on the"
            + " monitoring account itself (setup guide).");
    m.put(NOT_CONNECTED, "Not run: the connection to the database failed.");
    m.put(PENDING, "Not checked yet.");
    m.put(TARGET_DISABLED, "Monitoring of this database is turned off.");
    m.put(
        RUNNER_DISABLED,
        "Collection is turned off on this Argos server (argos.integrations.enabled=false).");
    m.put(
        BUDGET_EXCEEDED,
        "The item did not finish within its time budget; it is retried at its next interval.");
    m.put(UNKNOWN_ERROR, "Unexpected error. See the detail and the Argos server log.");
    m.put(
        COLLECTION_THROTTLED,
        "Monitoring queries took more than 1% of the last 5 minutes on this database; the item runs"
            + " less often until their cost falls. Check the database's load, or raise the item's"
            + " interval.");
    m.put(
        QUERY_STATS_TRUNCATED,
        "The statement statistics hold more rows than Argos reads per poll (10,000); the rows with"
            + " the most total time are read and the others are missed.");
    m.put(
        METRICS_PARTIAL,
        "Some metric groups could not be read (a missing privilege or feature, or a lock wait);"
            + " the others are collected. The facts name the groups that failed.");
    m.put(
        PG_STAT_STATEMENTS_MISSING,
        "The pg_stat_statements extension is not created in the database Argos connects to. Run"
            + " CREATE EXTENSION pg_stat_statements; there (setup guide); it also needs"
            + " pg_stat_statements in shared_preload_libraries.");
    m.put(
        PG_STAT_STATEMENTS_NOT_LOADED,
        "pg_stat_statements is not in shared_preload_libraries. Add it, keeping the libraries"
            + " already listed (on AWS in the DB parameter group), and restart the server.");
    m.put(
        PG_STAT_STATEMENTS_NOT_IN_PATH,
        "The pg_stat_statements extension is in a schema that is not on the monitoring account's"
            + " search_path. Add the schema with ALTER ROLE ... SET search_path, or recreate the"
            + " extension in schema public.");
    m.put(
        PG_STAT_STATEMENTS_UNTRUSTED,
        "The function pg_stat_statements(boolean) the monitoring account finds on its search_path"
            + " is not the extension's own; Argos does not call it. Remove the other function or"
            + " fix the account's search_path.");
    m.put(
        PG_STAT_STATEMENTS_EVICTING,
        "pg_stat_statements keeps discarding statements because it is full"
            + " (pg_stat_statements.max): statistics of less frequent statements are lost. Raise"
            + " pg_stat_statements.max (restart).");
    m.put(
        PG_MONITOR_MISSING,
        "The monitoring account sees only its own sessions and statements; the others show as"
            + " <insufficient privilege>. Run GRANT pg_monitor TO the account (PostgreSQL 9.6: the"
            + " argos.pg_stat_activity and argos.pg_stat_statements functions of the setup guide).");
    m.put(
        PG_QUERY_SIZE_SMALL,
        "track_activity_query_size is below 4096 bytes: longer statements of running sessions are"
            + " cut and get no plan. Set it to 4096 (restart; on AWS in the parameter group).");
    m.put(
        PG_EXPLAIN_FUNCTION_MISSING,
        "The explain function argos.explain_statement is not in the database Argos connects to, so"
            + " no plans are collected. Run the setup step for plans in that database.");
    m.put(
        PG_EXPLAIN_FUNCTION_UNSAFE,
        "The explain function argos.explain_statement is owned by a superuser, is not SECURITY"
            + " DEFINER with a fixed search_path, or anyone may run it; Argos does not use it."
            + " Recreate it with the setup step.");
    m.put(
        SQLSERVER_SERVER_STATE_MISSING,
        "The monitoring login lacks VIEW SERVER STATE (SQL Server 2022 and later: VIEW SERVER"
            + " PERFORMANCE STATE): SQL Server then shows it only its own session and no statement"
            + " statistics, without an error. Grant it (setup guide):");
    m.put(
        SQLSERVER_DEFINITION_MISSING,
        "The monitoring login lacks VIEW DEFINITION in this database: the catalog shows it only the"
            + " objects it has a permission on, so the index list is incomplete. Run GRANT VIEW ANY"
            + " DEFINITION TO the login (setup guide).");
    m.put(
        SQLSERVER_XE_SESSION_MISSING,
        "No running extended event session keeps deadlock reports: the system_health session is"
            + " stopped and the optional argos_deadlocks session is not created. Start"
            + " system_health (ALTER EVENT SESSION system_health ON SERVER STATE = START) or run"
            + " the optional deadlock step of the setup guide.");
    m.put(
        ORACLE_VIEW_ACCESS_MISSING,
        "The monitoring account cannot read some of the V$ views Argos uses (the facts name them)."
            + " Run the GRANT SELECT ON SYS.V_$... steps of the setup guide (Amazon RDS:"
            + " rdsadmin.rdsadmin_util.grant_sys_object). Argos never needs SELECT_CATALOG_ROLE.");
    m.put(
        ORACLE_TIMED_STATISTICS_OFF,
        "TIMED_STATISTICS is FALSE (STATISTICS_LEVEL = BASIC): Oracle records no elapsed, CPU or"
            + " wait times, so query times and wait groups read zero. Set STATISTICS_LEVEL ="
            + " TYPICAL (the default).");
    m.put(
        ORACLE_INDEX_SCOPE_LIMITED,
        "The monitoring account cannot read SYS.DBA_INDEXES and SYS.DBA_IND_COLUMNS: only indexes"
            + " of tables it may access are listed. Grant SELECT on both views (setup guide); they"
            + " hold metadata only.");
    m.put(
        MYSQL_PERFORMANCE_SCHEMA_OFF,
        "The Performance Schema is off (performance_schema = OFF), so MySQL keeps no statement"
            + " statistics and no session waits. Set performance_schema = ON in my.cnf (Amazon RDS"
            + " and Aurora: performance_schema = 1 in the DB parameter group) and restart.");
    m.put(
        MYSQL_CONSUMER_DISABLED,
        "A Performance Schema consumer this item reads is disabled (the facts name it). Run"
            + " UPDATE performance_schema.setup_consumers SET ENABLED = 'YES' WHERE NAME IN (...);"
            + " as an administrator (setup guide); it is lost at restart, so also add"
            + " performance-schema-consumer-<name> = ON to my.cnf.");
    m.put(
        MYSQL_PROCESS_MISSING,
        "The monitoring account lacks PROCESS: MySQL then hides other sessions' transactions, lock"
            + " waits and InnoDB metrics without an error. Run GRANT PROCESS ON *.* TO the account"
            + " (setup guide).");
    m.put(
        MYSQL_DIGEST_TABLE_FULL,
        "The statement digest table is full (performance_schema_digests_size): new statements are"
            + " counted only in one row without text and are missing from the top queries. Raise"
            + " performance_schema_digests_size (restart), or TRUNCATE"
            + " performance_schema.events_statements_summary_by_digest to start over.");
    m.put(
        MYSQL_EXPLAIN_PROCEDURE_MISSING,
        "The EXPLAIN procedures are not installed (argos.explain_statement and an"
            + " explain_statement procedure in each schema to explain), or the account may not run"
            + " them, so no plans are collected for these schemas. Run the setup steps for plans.");
    m.put(
        MYSQL_TEXT_LENGTH_SHORT,
        "MySQL keeps statement texts of at most performance_schema_max_sql_text_length bytes"
            + " (default 1024): longer statements are cut and get no plan. Set it, max_digest_length"
            + " and performance_schema_max_digest_length to 4096 (restart; Amazon RDS and Aurora: in"
            + " the parameter group).");
    m.put(
        MYSQL_METADATA_HIDDEN,
        "The monitoring account sees no table or index definitions of the application schemas."
            + " Run GRANT REFERENCES ON <schema>.* TO the account for each schema: it shows the"
            + " definitions in information_schema without access to the data.");
    return Collections.unmodifiableMap(m);
  }
}
