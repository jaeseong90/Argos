/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.pool.fixture;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.apache.commons.dbcp2.BasicDataSource;
import org.apache.tomcat.jdbc.pool.PoolProperties;

/**
 * The application side of the JDBC resource tracking tests over real pools (10 §20.1, T-AG-112):
 * correct and faulty uses of a pooled connection over in-memory H2. Loaded child first by the
 * test's {@code AdvisingLoader} together with the pool libraries and H2, all advised by the JDBC
 * and pool modules, so every JDBC call below runs through the agent's advice.
 */
public final class JdbcResourceFixtures {
  private JdbcResourceFixtures() {}

  private static String url(String database) {
    return "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1";
  }

  /**
   * A pool of {@code kind} ({@code hikari}, {@code tomcat}, {@code dbcp2}) named {@code name} over
   * {@code database} whose connections start with auto-commit {@code autoCommit}; the pool exists
   * and its table {@code ITEM} too.
   */
  public static DataSource pool(String kind, String name, String database, boolean autoCommit)
      throws SQLException {
    DataSource dataSource;
    if (kind.equals("hikari")) {
      HikariConfig config = new HikariConfig();
      config.setJdbcUrl(url(database));
      config.setDriverClassName("org.h2.Driver");
      config.setUsername("sa");
      config.setPassword("");
      config.setMaximumPoolSize(4);
      config.setMinimumIdle(1);
      config.setAutoCommit(autoCommit);
      config.setPoolName(name);
      dataSource = new HikariDataSource(config);
    } else if (kind.equals("tomcat")) {
      PoolProperties properties = new PoolProperties();
      properties.setUrl(url(database));
      properties.setDriverClassName("org.h2.Driver");
      properties.setUsername("sa");
      properties.setPassword("");
      properties.setMaxActive(4);
      properties.setMaxIdle(4);
      properties.setInitialSize(0);
      properties.setMinIdle(0);
      properties.setDefaultAutoCommit(autoCommit);
      properties.setName(name);
      dataSource = new org.apache.tomcat.jdbc.pool.DataSource(properties);
    } else {
      BasicDataSource basic = new BasicDataSource();
      basic.setUrl(url(database));
      basic.setDriverClassName("org.h2.Driver");
      basic.setUsername("sa");
      basic.setPassword("");
      basic.setMaxTotal(4);
      basic.setMaxIdle(4);
      basic.setDefaultAutoCommit(autoCommit);
      dataSource = basic;
    }
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE IF NOT EXISTS ITEM (ID INT PRIMARY KEY, NAME VARCHAR(20))");
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
    }
    return dataSource;
  }

  /** Correct use: auto-commit off, a write, commit, auto-commit back on, reads, all closed. */
  public static int clean(DataSource dataSource, int id) throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      boolean before = connection.getAutoCommit();
      connection.setAutoCommit(false);
      try (PreparedStatement insert =
          connection.prepareStatement("MERGE INTO ITEM (ID, NAME) KEY (ID) VALUES (?, ?)")) {
        insert.setInt(1, id);
        insert.setString(2, "item");
        insert.executeUpdate();
      }
      connection.commit();
      connection.setAutoCommit(before);
      int rows = 0;
      try (PreparedStatement select = connection.prepareStatement("SELECT ID FROM ITEM");
          ResultSet result = select.executeQuery()) {
        while (result.next()) {
          rows++;
        }
      }
      return rows;
    }
  }

  /** Reads with auto-commit off, returned without commit: no write, no issue. */
  public static void readOnly(DataSource dataSource) throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (Statement statement = connection.createStatement();
          ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM ITEM")) {
        result.next();
      }
    }
  }

  /** A connection borrowed and never returned (the test closes it later). */
  public static Connection leak(DataSource dataSource) throws SQLException {
    Connection connection = dataSource.getConnection();
    try (Statement statement = connection.createStatement()) {
      statement.execute("SELECT 1");
    }
    return connection;
  }

  /** A plain statement left open; returns it (to tell whether the pool closed it, U-21). */
  public static Statement statementLeak(DataSource dataSource) throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      Statement statement = connection.createStatement();
      statement.execute("SELECT 1");
      return statement;
    }
  }

  /** A prepared statement and its result set left open. */
  public static void resultSetLeak(DataSource dataSource) throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      PreparedStatement select = connection.prepareStatement("SELECT X FROM SYSTEM_RANGE(1, 5)");
      ResultSet result = select.executeQuery();
      result.next();
    }
  }

  /**
   * A write with auto-commit off returned without commit; {@code setAutoCommitOff} false relies on
   * the pool's default.
   */
  public static void commitMissing(DataSource dataSource, int id, boolean setAutoCommitOff)
      throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      if (setAutoCommitOff) {
        connection.setAutoCommit(false);
      }
      try (PreparedStatement update =
          connection.prepareStatement("MERGE INTO ITEM (ID, NAME) KEY (ID) VALUES (?, ?)")) {
        update.setInt(1, id);
        update.setString(2, "uncommitted");
        update.executeUpdate();
      }
    }
  }

  /** Reads {@code rows} rows of one execution, everything closed; returns the rows read. */
  public static int fetch(DataSource dataSource, int rows) throws SQLException {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement select =
            connection.prepareStatement("SELECT X FROM SYSTEM_RANGE(1, ?)")) {
      select.setInt(1, rows);
      int read = 0;
      try (ResultSet result = select.executeQuery()) {
        while (result.next()) {
          read++;
        }
      }
      return read;
    }
  }

  /** True when {@code statement} reports itself closed. */
  public static boolean closed(Statement statement) throws SQLException {
    return statement.isClosed();
  }

  /** Closes a connection. */
  public static void close(Connection connection) throws SQLException {
    connection.close();
  }

  /** Closes a pool's data source. */
  public static void shutdown(DataSource dataSource) throws Exception {
    if (dataSource instanceof AutoCloseable) {
      ((AutoCloseable) dataSource).close();
    } else if (dataSource instanceof org.apache.tomcat.jdbc.pool.DataSource) {
      ((org.apache.tomcat.jdbc.pool.DataSource) dataSource).close(true);
    }
  }
}
