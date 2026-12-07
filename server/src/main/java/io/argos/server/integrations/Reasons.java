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
    return Collections.unmodifiableMap(m);
  }
}
