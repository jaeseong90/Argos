/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.spi.FixedSql;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Opens the read-only monitoring connection of a target (docs/21 section 3.3): the selected driver
 * of the {@link DriverRegistry}, the {@link ConnectionPlan}, autocommit, and the vendor's session
 * limits. Nothing here needs a superuser or SYSDBA (managed services have none): the session
 * settings change only the monitoring session itself.
 *
 * <p>A session setting the server does not know (an older version without the variable, such as
 * {@code max_execution_time} on MySQL 5.6) is reported as unsupported and does not change the
 * health; any other refusal is reported as refused and makes the health a warning ({@code
 * session_settings_partial}). The JDBC query timeout bounds every statement either way.
 *
 * <table>
 *   <caption>Session limits</caption>
 *   <tr><th>Vendor</th><th>Set at connect</th></tr>
 *   <tr><td>PostgreSQL</td><td>statement_timeout 5 s, lock_timeout 100 ms,
 *       idle_in_transaction_session_timeout 30 s, default_transaction_read_only on</td></tr>
 *   <tr><td>MySQL</td><td>max_execution_time 5 s (5.7.8 and later), lock_wait_timeout 5 s,
 *       innodb_lock_wait_timeout 5 s, transaction read only</td></tr>
 *   <tr><td>SQL Server</td><td>LOCK_TIMEOUT 1000 ms, DEADLOCK_PRIORITY LOW, READ UNCOMMITTED</td></tr>
 *   <tr><td>Oracle</td><td>none (JDBC query timeout; the account's profile limits CPU and
 *       reads, docs/21 section 3.3)</td></tr>
 * </table>
 */
public final class TargetConnector {

  private static final List<FixedSql> POSTGRES =
      List.of(
          FixedSql.of("SET statement_timeout = '5s'"),
          FixedSql.of("SET lock_timeout = '100ms'"),
          FixedSql.of("SET idle_in_transaction_session_timeout = '30s'"),
          FixedSql.of("SET default_transaction_read_only = on"));

  private static final List<FixedSql> MYSQL =
      List.of(
          FixedSql.of("SET SESSION max_execution_time = 5000"),
          FixedSql.of("SET SESSION lock_wait_timeout = 5"),
          FixedSql.of("SET SESSION innodb_lock_wait_timeout = 5"),
          FixedSql.of("SET SESSION TRANSACTION READ ONLY"));

  private static final List<FixedSql> SQLSERVER =
      List.of(
          FixedSql.of("SET LOCK_TIMEOUT 1000"),
          FixedSql.of("SET DEADLOCK_PRIORITY LOW"),
          FixedSql.of("SET TRANSACTION ISOLATION LEVEL READ UNCOMMITTED"));

  /**
   * An open connection and the session settings the server did not take.
   *
   * @param connection the connection (the caller closes it)
   * @param refusedSettings statements the server refused (health warning)
   * @param unsupportedSettings statements of variables the server version does not have
   * @param driver the driver used
   */
  public record Opened(
      TargetConnection connection,
      List<String> refusedSettings,
      List<String> unsupportedSettings,
      DriverRegistry.DriverHandle driver) {

    /** Copies the lists. */
    public Opened {
      refusedSettings = List.copyOf(refusedSettings);
      unsupportedSettings = List.copyOf(unsupportedSettings);
    }
  }

  private final Clock clock;

  public TargetConnector(Clock clock) {
    this.clock = clock;
  }

  /**
   * Connects.
   *
   * @param trust the files of the spec's CA bundle, or null when it has none
   * @throws SQLException as the driver throws it (classify with {@link FailureClassifier})
   */
  public Opened open(
      TargetSpec spec,
      String password,
      DriverRegistry.DriverHandle driver,
      TrustFiles.@Nullable Trust trust)
      throws SQLException {
    ConnectionPlan plan = ConnectionPlan.of(spec, password, trust);
    Connection raw = driver.driver().connect(plan.url(), plan.properties());
    if (raw == null) {
      // The driver does not accept the URL: a wrong driver for the vendor.
      throw new SQLNonTransientConnectionException(
          "the driver does not accept the connection URL", "08001");
    }
    TargetConnection connection =
        new TargetConnection(raw, spec.vendor(), clock, driver.generation());
    try {
      raw.setAutoCommit(true);
      if (spec.vendor() != Vendor.ORACLE) {
        // Oracle's setReadOnly starts a read-only transaction that would pin a read point;
        // the Oracle account is read-only by its grants (docs/21 section 5.1).
        raw.setReadOnly(true);
      }
      List<String> refused = new ArrayList<>();
      List<String> unsupported = new ArrayList<>();
      for (FixedSql setting : settings(spec.vendor())) {
        try {
          connection.execute(setting);
        } catch (SQLException e) {
          if (e.getSQLState() != null && e.getSQLState().startsWith("08")) {
            throw e;
          }
          if (unknownVariable(spec.vendor(), e)) {
            unsupported.add(setting.text());
          } else {
            refused.add(setting.text());
          }
        }
      }
      return new Opened(connection, refused, unsupported, driver);
    } catch (SQLException | RuntimeException e) {
      connection.close();
      throw e;
    }
  }

  /** Whether the server refused a setting because it does not have the variable. */
  static boolean unknownVariable(Vendor vendor, SQLException e) {
    return switch (vendor) {
      case POSTGRESQL -> "42704".equals(e.getSQLState());
      case MYSQL -> e.getErrorCode() == 1193;
      case SQLSERVER, ORACLE -> false;
    };
  }

  /** The session statements of a vendor (tests). */
  static List<FixedSql> settings(Vendor vendor) {
    return switch (vendor) {
      case POSTGRESQL -> POSTGRES;
      case MYSQL -> MYSQL;
      case SQLSERVER -> SQLSERVER;
      case ORACLE -> List.of();
    };
  }
}
