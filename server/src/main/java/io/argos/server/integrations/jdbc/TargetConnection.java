/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.RowReader;
import io.argos.server.integrations.spi.SqlSession;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The runner's one connection to a monitored database (docs/21 section 3.3): autocommit, read-only
 * where the driver makes that a server setting, the vendor's session limits set at connect ({@link
 * TargetConnector}). The only class of the server that creates statements on a monitored database,
 * and only from {@link FixedSql} texts ({@code IntegrationRulesTest}).
 *
 * <p>Every statement runs with a query timeout of {@value SqlSession#STATEMENT_TIMEOUT_SECONDS}
 * seconds or the time left before the current deadline, whichever is shorter (at least one second),
 * and stops at its row limit. Not thread-safe: the runner uses a connection on one worker at a
 * time.
 */
public final class TargetConnection implements SqlSession, AutoCloseable {

  private final Connection connection;
  private final Vendor vendor;
  private final Clock clock;
  private final long generation;
  private final Instant openedAt;
  private @Nullable Instant deadline;

  TargetConnection(Connection connection, Vendor vendor, Clock clock, long generation) {
    this.connection = Objects.requireNonNull(connection, "connection");
    this.vendor = vendor;
    this.clock = clock;
    this.generation = generation;
    this.openedAt = clock.instant();
  }

  @Override
  public Vendor vendor() {
    return vendor;
  }

  /** The driver generation it was opened with ({@link DriverRegistry.DriverHandle#generation}). */
  public long generation() {
    return generation;
  }

  /** When it was opened. */
  public Instant openedAt() {
    return openedAt;
  }

  /** Sets the deadline of the following statements (null: only the statement timeout). */
  public void deadline(@Nullable Instant value) {
    this.deadline = value;
  }

  @Override
  public <T> List<T> query(FixedSql sql, int maxRows, RowReader<T> reader, Object... parameters)
      throws SQLException {
    if (maxRows < 1 || maxRows > MAX_ROWS) {
      throw new IllegalArgumentException("maxRows 1 to " + MAX_ROWS);
    }
    int timeout = timeoutSeconds();
    try (PreparedStatement ps = connection.prepareStatement(sql.text())) {
      ps.setQueryTimeout(timeout);
      ps.setMaxRows(maxRows);
      ps.setFetchSize(Math.min(maxRows, 500));
      for (int i = 0; i < parameters.length; i++) {
        ps.setObject(i + 1, parameters[i]);
      }
      List<T> rows = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rows.size() < maxRows && rs.next()) {
          rows.add(reader.read(rs));
        }
      }
      return rows;
    }
  }

  /** Runs a fixed statement without a result (the session settings of {@link TargetConnector}). */
  void execute(FixedSql sql) throws SQLException {
    int timeout = timeoutSeconds();
    try (Statement st = connection.createStatement()) {
      st.setQueryTimeout(timeout);
      st.execute(sql.text());
    }
  }

  @Override
  public String productVersion() throws SQLException {
    String v = connection.getMetaData().getDatabaseProductVersion();
    return v == null ? "" : v;
  }

  /** Whether the connection is open and answers within a second. */
  public boolean isValid() {
    try {
      return !connection.isClosed() && connection.isValid(1);
    } catch (SQLException | RuntimeException e) {
      return false;
    }
  }

  /** The underlying connection's TLS state is not exposed by JDBC; this says what was asked. */
  @Override
  public void close() {
    try {
      connection.close();
    } catch (SQLException | RuntimeException e) {
      // a broken connection may fail to close; nothing is left to release on our side
    }
  }

  private int timeoutSeconds() throws SQLTimeoutException {
    int timeout = STATEMENT_TIMEOUT_SECONDS;
    Instant d = deadline;
    if (d != null) {
      Duration left = Duration.between(clock.instant(), d);
      if (left.isNegative() || left.isZero()) {
        throw new SQLTimeoutException("the time budget of the item is spent");
      }
      long seconds = Math.max(1, (left.toMillis() + 999) / 1000);
      timeout = (int) Math.min(timeout, seconds);
    }
    return timeout;
  }
}
