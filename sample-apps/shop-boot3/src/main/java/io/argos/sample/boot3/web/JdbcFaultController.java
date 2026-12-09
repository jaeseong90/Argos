/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.boot3.web;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Deliberate JDBC resource faults for the agent's resource tracking (10 §20.1, ADR-0011 C-309, the
 * switch {@code /api/jdbc-fault?kind=} of 18 A.28 T-AG-114). Every fault gives its resources back
 * by itself soon after (a leaked connection is closed by a timer, a long hold ends, the pool closes
 * open statements and rolls back on return), so that repeated runs never dry the pool. Outside the
 * shop catalog: no other sample app has it.
 *
 * <ul>
 *   <li>{@code connection_not_closed}: a connection still open when the request ends, closed 2 s
 *       later by a timer thread;
 *   <li>{@code statement_not_closed}: a statement left open on a returned connection;
 *   <li>{@code resultset_not_closed}: a statement and its result set left open;
 *   <li>{@code commit_missing}: auto-commit off, an UPDATE that changes nothing, returned without
 *       commit (the pool rolls back);
 *   <li>{@code fetch_excess}: one query reading every order item (20,000 rows);
 *   <li>{@code connection_held_long}: a connection held {@code ms} milliseconds (default 6,000) in
 *       the request, or with {@code outside=true} on a thread of its own (no transaction).
 * </ul>
 */
@RestController
public class JdbcFaultController {

  private static final ScheduledExecutorService CLOSER =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "jdbc-fault-closer");
            thread.setDaemon(true);
            return thread;
          });

  private final DataSource dataSource;

  public JdbcFaultController(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  @GetMapping("/api/jdbc-fault")
  public ResponseEntity<Map<String, Object>> fault(
      @RequestParam(name = "kind") String kind,
      @RequestParam(name = "ms", defaultValue = "6000") long ms,
      @RequestParam(name = "outside", defaultValue = "false") boolean outside)
      throws SQLException, InterruptedException {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("kind", kind);
    switch (kind) {
      case "connection_not_closed" -> connectionNotClosed();
      case "statement_not_closed" -> statementNotClosed();
      case "resultset_not_closed" -> resultSetNotClosed();
      case "commit_missing" -> commitMissing();
      case "fetch_excess" -> result.put("rows", fetchExcess());
      case "connection_held_long" -> {
        long hold = Math.max(0, Math.min(ms, 120_000));
        if (outside) {
          Thread holder = new Thread(() -> holdQuietly(hold), "jdbc-fault-holder");
          holder.setDaemon(true);
          holder.start();
        } else {
          hold(hold);
        }
        result.put("held_ms", hold);
        result.put("outside", outside);
      }
      default -> {
        result.put("error", "unknown kind");
        return ResponseEntity.badRequest().body(result);
      }
    }
    result.put("ok", true);
    return ResponseEntity.ok(result);
  }

  private void connectionNotClosed() throws SQLException {
    Connection connection = dataSource.getConnection();
    try (Statement statement = connection.createStatement()) {
      statement.execute("SELECT 1");
    }
    // Closed later on purpose; the scheduled task swallows its own failures.
    var unused = CLOSER.schedule(() -> closeQuietly(connection), 2, TimeUnit.SECONDS);
  }

  @SuppressWarnings("resource") // the statement is left open on purpose (the pool closes it)
  private void statementNotClosed() throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      Statement statement = connection.createStatement();
      statement.execute("SELECT 1");
    }
  }

  @SuppressWarnings("resource") // statement and result set left open on purpose
  private void resultSetNotClosed() throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      PreparedStatement select = connection.prepareStatement("SELECT id FROM orders WHERE id < ?");
      select.setLong(1, 10);
      ResultSet rows = select.executeQuery();
      rows.next();
    }
  }

  private void commitMissing() throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement update =
          connection.prepareStatement("UPDATE orders SET status = status WHERE id = ?")) {
        update.setLong(1, 1L);
        update.executeUpdate();
      }
    }
  }

  private long fetchExcess() throws SQLException {
    long read = 0;
    try (Connection connection = dataSource.getConnection();
        PreparedStatement select = connection.prepareStatement("SELECT id FROM order_items");
        ResultSet rows = select.executeQuery()) {
      while (rows.next()) {
        read++;
      }
    }
    return read;
  }

  private void hold(long ms) throws SQLException, InterruptedException {
    try (Connection connection = dataSource.getConnection()) {
      try (Statement statement = connection.createStatement()) {
        statement.execute("SELECT 1");
      }
      Thread.sleep(ms);
    }
  }

  private void holdQuietly(long ms) {
    try {
      hold(ms);
    } catch (SQLException e) {
      // The fault only holds a connection; a failure leaves nothing open.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void closeQuietly(Connection connection) {
    try {
      connection.close();
    } catch (SQLException e) {
      // Already closed or broken: the pool takes it back either way.
    }
  }
}
