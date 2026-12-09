/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.agent.bootstrap.AgentControl;
import io.argos.agent.bootstrap.CallDepth;
import io.argos.agent.bootstrap.ConnTrack;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TestControls;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.jdbc.JdbcLeakSettings;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.core.trace.TxIdGenerator;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * JDBC resource tracking through the module's real advice (10 §20.1, ADR-0011 C-309 to C-311,
 * DSN-10-21): the generated JDBC classes of {@link AdvisedJdbc} (routing data sources over a pool
 * over a driver wrapper over the driver, lazy handles, a pool handing out JDK proxies) against the
 * real tracer with tracking on. The application's results and exceptions stay as they are; the
 * pools of the real libraries over H2 are {@code JdbcResourcePoolTest} (pool module, T-AG-112).
 */
@Tag("req:F-A03")
@Tag("req:C-309")
class ConnTrackTest {
  private final List<Transaction> ended =
      Collections.synchronizedList(new ArrayList<Transaction>());
  private final AgentControl control = TestControls.newControl();
  private final Dictionary dictionary = new Dictionary();
  private TracerImpl core;
  private TestTracer tracer;
  private int adviceErrorsBefore;
  private AdvisedJdbc.Driver driver;

  @BeforeEach
  void installTracer() {
    core =
        new TracerImpl(
            dictionary,
            new TracerImpl.Sink() {
              @Override
              public void accept(Transaction tx) {
                ended.add(tx);
              }
            },
            control,
            new TxIdGenerator(),
            1000,
            100);
    core.jdbcSettings(JdbcLeakSettings.DEFAULTS);
    tracer = new TestTracer(core);
    tracer.jdbcTracking = true;
    control.installTracer(tracer);
    adviceErrorsBefore = ModuleHealth.errors(JdbcModule.MODULE_ID);
    driver = new AdvisedJdbc.Driver();
  }

  @AfterEach
  void uninstallTracer() {
    TraceContext leftover = core.current();
    if (leftover != null) {
      core.end(leftover, 0, null, null, null, System.nanoTime());
    }
    control.installTracer(null);
    core.jdbcSettings(JdbcLeakSettings.DEFAULTS);
    assertThat(ModuleHealth.errors(JdbcModule.MODULE_ID))
        .as("advice errors (suppressed exceptions)")
        .isEqualTo(adviceErrorsBefore);
    assertThat(CallDepth.depth(CallDepth.JDBC_STATEMENT)).isZero();
    assertThat(CallDepth.depth(CallDepth.JDBC_CONNECTION)).isZero();
    assertThat(CallDepth.depth(CallDepth.JDBC_DATASOURCE)).isZero();
  }

  interface Body {
    void run(TraceContext ctx) throws Exception;
  }

  private Transaction run(Body body) throws Exception {
    int before = ended.size();
    TraceContext ctx = core.begin(Kind.HTTP, "GET /api/orders", System.nanoTime());
    try {
      body.run(ctx);
    } finally {
      core.end(ctx, 200, null, null, null, System.nanoTime());
    }
    assertThat(ended).hasSize(before + 1);
    return ended.get(before);
  }

  /** Routing over routing over a pool over a driver wrapper over the driver. */
  private DataSource fiveLayers() {
    DataSource pool = AdvisedJdbc.pool(AdvisedJdbc.pool(AdvisedJdbc.driver(driver)));
    tracer.pool(pool, "HikariPool-orders");
    return AdvisedJdbc.routing(AdvisedJdbc.routing(pool));
  }

  private static List<Integer> issues(Transaction tx) {
    List<Integer> kinds = new ArrayList<Integer>();
    StepBuffer steps = tx.steps();
    for (int i = 0; i < steps.size(); i++) {
      if (steps.type(i) == StepType.JDBC_ISSUE) {
        kinds.add(steps.status(i));
      }
    }
    return kinds;
  }

  private static List<Integer> types(Transaction tx) {
    List<Integer> types = new ArrayList<Integer>();
    StepBuffer steps = tx.steps();
    for (int i = 0; i < steps.size(); i++) {
      types.add(steps.type(i));
    }
    return types;
  }

  private static int index(Transaction tx, int kind) {
    StepBuffer steps = tx.steps();
    for (int i = 0; i < steps.size(); i++) {
      if (steps.type(i) == StepType.JDBC_ISSUE && steps.status(i) == kind) {
        return i;
      }
    }
    return -1;
  }

  // --- CONNECTION_NOT_CLOSED ------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-100a a connection of the transaction still open at its end: one CONNECTION_NOT_CLOSED"
          + " step under the DBC step (name = the pool), the flag bit; the later close frees it")
  void notClosed() throws Exception {
    final DataSource dataSource = fiveLayers();
    final Connection[] leaked = new Connection[1];
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                leaked[0] = dataSource.getConnection();
                Statement statement = leaked[0].createStatement();
                statement.execute("select 1");
                statement.close();
              }
            });
    assertThat(types(tx)).containsExactly(StepType.DBC, StepType.SQL, StepType.JDBC_ISSUE);
    assertThat(issues(tx)).containsExactly(ConnTrack.CONNECTION_NOT_CLOSED);
    int i = index(tx, ConnTrack.CONNECTION_NOT_CLOSED);
    assertThat(tx.steps().parent(i)).as("under the DBC step").isZero();
    assertThat(dictionary.text(tx.steps().nameId(i))).isEqualTo("HikariPool-orders");
    assertThat(tx.jdbcIssueFlags()).isEqualTo(ConnTrack.bit(ConnTrack.CONNECTION_NOT_CLOSED));
    assertThat(core.jdbcLeaks().tracked()).isOne();
    leaked[0].close();
    assertThat(core.jdbcLeaks().tracked()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-100b/e connections, statements and result sets closed through every wrapper level"
          + " (nested close calls of a routing chain and a driver wrapper): no issue, nothing listed")
  void cleanThroughLayers() throws Exception {
    final DataSource dataSource = fiveLayers();
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                Connection connection = dataSource.getConnection();
                connection.setAutoCommit(false);
                PreparedStatement insert =
                    connection.prepareStatement("insert into item (id) values (?)");
                insert.setLong(1, 1L);
                insert.executeUpdate();
                insert.close();
                PreparedStatement select = connection.prepareStatement("select * from item");
                ResultSet rows = select.executeQuery();
                while (rows.next()) {
                  rows.getLong(1);
                }
                rows.close();
                select.close();
                connection.commit();
                connection.setAutoCommit(true);
                connection.close();
              }
            });
    assertThat(issues(tx)).isEmpty();
    assertThat(tx.jdbcIssueFlags()).isZero();
    assertThat(core.jdbcLeaks().tracked()).isZero();
    assertThat(driver.closes.get()).as("the close reached the driver").isOne();
  }

  @Test
  @DisplayName(
      "T-AG-100c a connection handed to another thread that closes it after the transaction"
          + " ended: no CONNECTION_NOT_CLOSED")
  void handedToAnotherThread() throws Exception {
    final DataSource dataSource = fiveLayers();
    final AtomicReference<Connection> handed = new AtomicReference<Connection>();
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                handed.set(dataSource.getConnection());
                final TraceContext transaction = ctx;
                Thread user =
                    new Thread(
                        new Runnable() {
                          @Override
                          public void run() {
                            io.argos.agent.bootstrap.Scope scope = core.activate(transaction);
                            try {
                              handed.get().createStatement().execute("select 1");
                            } catch (SQLException e) {
                              throw new IllegalStateException(e);
                            } finally {
                              scope.close();
                            }
                          }
                        });
                user.start();
                user.join();
              }
            });
    assertThat(issues(tx)).doesNotContain(ConnTrack.CONNECTION_NOT_CLOSED);
    handed.get().close();
    assertThat(core.jdbcLeaks().tracked()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-100d a lazy handle (JDK proxy without a pool) is no borrow; the real acquisition at its"
          + " first use is, and closing the handle returns it")
  void lazyHandles() throws Exception {
    final DataSource pool = AdvisedJdbc.pool(AdvisedJdbc.driver(driver));
    tracer.pool(pool, "HikariPool-lazy");
    final DataSource lazy = AdvisedJdbc.lazy(pool);
    Transaction unused =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                lazy.getConnection();
              }
            });
    assertThat(issues(unused)).as("never used: nothing acquired").isEmpty();
    assertThat(core.jdbcLeaks().tracked()).isZero();
    Transaction used =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                Connection handle = lazy.getConnection();
                Statement statement = handle.createStatement();
                statement.execute("select 1");
                statement.close();
                handle.close();
              }
            });
    assertThat(issues(used)).isEmpty();
    assertThat(core.jdbcLeaks().tracked()).isZero();
    Transaction leaked =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                lazy.getConnection().createStatement().close();
              }
            });
    assertThat(issues(leaked)).containsExactly(ConnTrack.CONNECTION_NOT_CLOSED);
  }

  @Test
  @DisplayName(
      "T-AG-100f a close that throws still returns the borrow; the application gets the exception")
  void closeThatThrows() throws Exception {
    final DataSource dataSource = fiveLayers();
    final SQLException failure = new SQLException("close failed");
    driver.closeFailure = failure;
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                final Connection connection = dataSource.getConnection();
                assertThatThrownBy(connection::close).isSameAs(failure);
              }
            });
    assertThat(issues(tx)).isEmpty();
    assertThat(core.jdbcLeaks().tracked()).isZero();
  }

  // --- STATEMENT / RESULTSET ------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-101a/b/c the return with an open plain statement: STATEMENT_NOT_CLOSED (its SQL, under"
          + " its SQL step); an open statement with an open result set adds RESULTSET_NOT_CLOSED; a"
          + " closed statement with an unclosed result set counts nothing")
  void statementsAndResultSets() throws Exception {
    final DataSource dataSource = fiveLayers();
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                Connection first = dataSource.getConnection();
                first.createStatement().execute("select 1 from dual");
                PreparedStatement closed = first.prepareStatement("select * from closed");
                closed.executeQuery();
                closed.close();
                first.close();
                Connection second = dataSource.getConnection();
                PreparedStatement open = second.prepareStatement("select * from open_rows");
                ResultSet rows = open.executeQuery();
                rows.next();
                second.close();
              }
            });
    assertThat(issues(tx))
        .containsExactly(
            ConnTrack.STATEMENT_NOT_CLOSED,
            ConnTrack.STATEMENT_NOT_CLOSED,
            ConnTrack.RESULTSET_NOT_CLOSED);
    StepBuffer steps = tx.steps();
    int first = index(tx, ConnTrack.STATEMENT_NOT_CLOSED);
    assertThat(steps.rows(first)).isOne();
    assertThat(dictionary.text(steps.nameId(first))).isEqualTo("select ? from dual");
    assertThat(steps.type(steps.parent(first))).isEqualTo(StepType.SQL);
    int result = index(tx, ConnTrack.RESULTSET_NOT_CLOSED);
    assertThat(dictionary.text(steps.nameId(result))).isEqualTo("select * from open_rows");
    assertThat(core.jdbcLeaks().tracked()).isZero();
  }

  // --- COMMIT_MISSING -------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-102a/b/c/d auto-commit off, a write, a return without commit: COMMIT_MISSING under the"
          + " write; reads only, a commit, a rollback or setAutoCommit(true): none")
  void commitMissing() throws Exception {
    final DataSource dataSource = fiveLayers();
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                write(dataSource, null);
                write(dataSource, "commit");
                write(dataSource, "rollback");
                write(dataSource, "autocommit");
                Connection reads = dataSource.getConnection();
                reads.setAutoCommit(false);
                PreparedStatement select = reads.prepareStatement("select * from item");
                select.executeQuery().close();
                select.close();
                reads.close();
              }
            });
    assertThat(issues(tx)).containsExactly(ConnTrack.COMMIT_MISSING);
    int i = index(tx, ConnTrack.COMMIT_MISSING);
    StepBuffer steps = tx.steps();
    assertThat(dictionary.text(steps.nameId(i))).isEqualTo("HikariPool-orders");
    assertThat(dictionary.text(steps.nameId(steps.parent(i))))
        .isEqualTo("update item set name = ? where id = ?");
  }

  private static void write(DataSource dataSource, String then) throws SQLException {
    Connection connection = dataSource.getConnection();
    connection.setAutoCommit(false);
    PreparedStatement update = connection.prepareStatement("update item set name = ? where id = ?");
    update.setString(1, "x");
    update.setLong(2, 1L);
    update.executeUpdate();
    update.close();
    if ("commit".equals(then)) {
      connection.commit();
    } else if ("rollback".equals(then)) {
      connection.rollback();
    } else if ("autocommit".equals(then)) {
      connection.setAutoCommit(true);
    }
    connection.close();
  }

  // --- FETCH_EXCESS ---------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-104a/b reading jdbc.fetch.excess-rows rows of one execution: one FETCH_EXCESS under the"
          + " SQL step with the rows fetched, at the result set's close")
  void fetchExcess() throws Exception {
    core.jdbcSettings(
        new JdbcLeakSettings(true, 60_000, 1, true, Collections.<String>emptyList(), 60, 100));
    driver.rows = 150;
    final DataSource dataSource = fiveLayers();
    Transaction tx =
        run(
            new Body() {
              @Override
              public void run(TraceContext ctx) throws Exception {
                Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement("select * from big");
                for (int run = 0; run < 2; run++) {
                  ResultSet rows = select.executeQuery();
                  int n = 0;
                  while (rows.next() && (run == 0 || n < 50)) {
                    n++;
                  }
                  rows.close();
                }
                select.close();
                connection.close();
              }
            });
    assertThat(issues(tx)).containsExactly(ConnTrack.FETCH_EXCESS);
    int i = index(tx, ConnTrack.FETCH_EXCESS);
    StepBuffer steps = tx.steps();
    assertThat(steps.rows(i)).isEqualTo(150);
    assertThat(steps.type(steps.parent(i))).isEqualTo(StepType.SQL);
  }

  // --- kill switch ----------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-110a/b jdbc.leak.enabled=false: nothing tracked, the SQL and DBC steps unchanged;"
          + " switched on again (no retransformation) the next borrow is tracked")
  void killSwitch() throws Exception {
    core.jdbcSettings(
        new JdbcLeakSettings(false, 60_000, 1, true, Collections.<String>emptyList(), 60, 10_000));
    final DataSource dataSource = fiveLayers();
    Body leak =
        new Body() {
          @Override
          public void run(TraceContext ctx) throws Exception {
            Connection connection = dataSource.getConnection();
            connection.createStatement().execute("select 1");
          }
        };
    Transaction off = run(leak);
    assertThat(types(off)).containsExactly(StepType.DBC, StepType.SQL);
    assertThat(off.jdbcIssueFlags()).isZero();
    assertThat(core.jdbcLeaks().tracked()).isZero();
    core.jdbcSettings(JdbcLeakSettings.DEFAULTS);
    Transaction on = run(leak);
    assertThat(issues(on)).containsExactly(ConnTrack.CONNECTION_NOT_CLOSED);
  }
}
