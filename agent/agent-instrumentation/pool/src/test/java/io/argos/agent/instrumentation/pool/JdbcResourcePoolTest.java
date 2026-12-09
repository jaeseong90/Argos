/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.pool;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.AgentControl;
import io.argos.agent.bootstrap.ConnTrack;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TestControls;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.jdbc.JdbcLeakSettings;
import io.argos.agent.core.metric.PoolRegistry;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.core.trace.TxIdGenerator;
import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.jdbc.JdbcModule;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * JDBC resource tracking over the real pools (10 §20.1, ADR-0011 C-309 to C-311, T-AG-112): the
 * JDBC and the pool module's advice inlined by {@link AdvisingLoader} into HikariCP 4.0.3, Tomcat
 * JDBC 9.0.83, DBCP2 2.9.0 and H2 2.1.214 (the Java 8 versions of the Spring Boot 2.7 BOM), as the
 * agent does at load time, against the real tracer and pool registry. Each kind is judged per pool,
 * correct use gives nothing, the pool default auto-commit is read through the registry's getter
 * (U-22) and whether the pool closes open statements on return is reported (U-21) in a {@code
 * [jp0-jdbc]} line. Runs on JDK 8 ({@code test}) and JDK 17 ({@code testJdk17}).
 */
@Tag("req:F-A03")
@Tag("req:C-309")
class JdbcResourcePoolTest {
  private static final String FIXTURES =
      "io.argos.agent.instrumentation.pool.fixture.JdbcResourceFixtures";
  private static final AtomicInteger DATABASES = new AtomicInteger();

  private final List<Transaction> ended =
      Collections.synchronizedList(new ArrayList<Transaction>());
  private final AgentControl control = TestControls.newControl();
  private final PoolRegistry registry = new PoolRegistry();
  private final Dictionary dictionary = new Dictionary();
  private final List<DataSource> open = new ArrayList<DataSource>();
  private TracerImpl tracer;
  private Class<?> fixtures;
  private int jdbcErrors;
  private int poolErrors;

  @BeforeEach
  void install() throws Exception {
    tracer =
        TracerImpl.builder()
            .dictionary(dictionary)
            .control(control)
            .pools(registry)
            .txIds(new TxIdGenerator())
            .sink(
                new TracerImpl.Sink() {
                  @Override
                  public void accept(Transaction tx) {
                    ended.add(tx);
                  }
                })
            .retainSteps(true)
            .maxSteps(1000)
            .errorThreshold(100)
            .build();
    tracer.jdbcSettings(
        new JdbcLeakSettings(true, 60_000, 1, true, Collections.<String>emptyList(), 60, 100));
    control.installTracer(tracer);
    AdvisingLoader loader =
        new AdvisingLoader(
            JdbcResourcePoolTest.class.getClassLoader(),
            new InstrumentationModule[] {new JdbcModule(), new PoolModule()},
            "com.zaxxer.hikari.",
            "org.apache.tomcat.jdbc.",
            "org.apache.commons.dbcp2.",
            "org.h2.",
            "io.argos.agent.instrumentation.pool.fixture.");
    fixtures = loader.loadClass(FIXTURES);
    jdbcErrors = ModuleHealth.errors(JdbcModule.MODULE_ID);
    poolErrors = ModuleHealth.errors(PoolModule.MODULE_ID);
  }

  @AfterEach
  void uninstall() throws Exception {
    TraceContext leftover = tracer.current();
    if (leftover != null) {
      tracer.end(leftover, 0, null, null, null, System.nanoTime());
    }
    for (int i = open.size() - 1; i >= 0; i--) {
      call("shutdown", open.get(i));
    }
    control.installTracer(null);
    tracer.jdbcSettings(JdbcLeakSettings.DEFAULTS);
    assertThat(ModuleHealth.errors(JdbcModule.MODULE_ID)).isEqualTo(jdbcErrors);
    assertThat(ModuleHealth.errors(PoolModule.MODULE_ID)).isEqualTo(poolErrors);
  }

  private Object call(String method, Object... args) throws Exception {
    for (Method candidate : fixtures.getMethods()) {
      if (candidate.getName().equals(method)
          && candidate.getParameterTypes().length == args.length) {
        try {
          return candidate.invoke(null, args);
        } catch (InvocationTargetException e) {
          if (e.getCause() instanceof Exception) {
            throw (Exception) e.getCause();
          }
          throw e;
        }
      }
    }
    throw new NoSuchMethodException(method);
  }

  private DataSource pool(String kind, boolean autoCommit) throws Exception {
    String name = kind + "-pool-" + DATABASES.incrementAndGet();
    DataSource dataSource = (DataSource) call("pool", kind, name, "jp0-" + name, autoCommit);
    open.add(dataSource);
    return dataSource;
  }

  interface Body {
    Object run() throws Exception;
  }

  private Transaction inTransaction(Body body) throws Exception {
    int before = ended.size();
    TraceContext ctx = tracer.begin(Kind.HTTP, "GET /api/jdbc", System.nanoTime());
    try {
      body.run();
    } finally {
      tracer.end(ctx, 200, null, null, null, System.nanoTime());
    }
    assertThat(ended).hasSize(before + 1);
    return ended.get(before);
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

  private static String jdk() {
    String version = System.getProperty("java.specification.version");
    return version.startsWith("1.") ? version.substring(2) : version;
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"hikari", "tomcat", "dbcp2"})
  @DisplayName(
      "T-AG-112a/b/c/f each kind on the real pool: CONNECTION_NOT_CLOSED, STATEMENT_NOT_CLOSED,"
          + " RESULTSET_NOT_CLOSED, COMMIT_MISSING, FETCH_EXCESS; correct use and reads with"
          + " auto-commit off give nothing; the application's results are unchanged")
  void kindsPerPool(String kind) throws Exception {
    final DataSource dataSource = pool(kind, true);
    Transaction clean =
        inTransaction(
            new Body() {
              @Override
              public Object run() throws Exception {
                assertThat((Integer) call("clean", dataSource, 1)).isOne();
                call("readOnly", dataSource);
                assertThat((Integer) call("fetch", dataSource, 50)).isEqualTo(50);
                return null;
              }
            });
    assertThat(issues(clean)).as(kind + " correct use").isEmpty();
    assertThat(clean.jdbcIssueFlags()).isZero();

    final Connection[] leaked = new Connection[1];
    Transaction notClosed =
        inTransaction(
            new Body() {
              @Override
              public Object run() throws Exception {
                leaked[0] = (Connection) call("leak", dataSource);
                return null;
              }
            });
    assertThat(issues(notClosed)).containsExactly(ConnTrack.CONNECTION_NOT_CLOSED);
    call("close", leaked[0]);

    final Statement[] statement = new Statement[1];
    Transaction statements =
        inTransaction(
            new Body() {
              @Override
              public Object run() throws Exception {
                statement[0] = (Statement) call("statementLeak", dataSource);
                call("resultSetLeak", dataSource);
                return null;
              }
            });
    assertThat(issues(statements))
        .containsExactly(
            ConnTrack.STATEMENT_NOT_CLOSED,
            ConnTrack.STATEMENT_NOT_CLOSED,
            ConnTrack.RESULTSET_NOT_CLOSED);
    boolean closedByPool = (Boolean) call("closed", statement[0]);

    Transaction commit =
        inTransaction(
            new Body() {
              @Override
              public Object run() throws Exception {
                call("commitMissing", dataSource, 2, true);
                return null;
              }
            });
    assertThat(issues(commit)).containsExactly(ConnTrack.COMMIT_MISSING);

    Transaction fetch =
        inTransaction(
            new Body() {
              @Override
              public Object run() throws Exception {
                assertThat((Integer) call("fetch", dataSource, 150)).isEqualTo(150);
                return null;
              }
            });
    assertThat(issues(fetch)).containsExactly(ConnTrack.FETCH_EXCESS);
    assertThat(tracer.jdbcLeaks().tracked()).as(kind + ": every borrow returned").isZero();
    System.out.println(
        "[jp0-jdbc] pool="
            + kind
            + " jdk="
            + jdk()
            + " kinds=ok statement_closed_by_pool_on_return="
            + closedByPool);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"hikari", "tomcat", "dbcp2"})
  @DisplayName(
      "T-AG-112d the pool's default auto-commit false is read through its getter (U-22): a write"
          + " returned without commit is COMMIT_MISSING without a setAutoCommit call")
  void poolDefaultAutoCommit(String kind) throws Exception {
    final DataSource dataSource = pool(kind, false);
    Transaction tx =
        inTransaction(
            new Body() {
              @Override
              public Object run() throws Exception {
                call("commitMissing", dataSource, 3, false);
                return null;
              }
            });
    assertThat(issues(tx)).containsExactly(ConnTrack.COMMIT_MISSING);
    System.out.println(
        "[jp0-jdbc] pool=" + kind + " jdk=" + jdk() + " default_autocommit_getter=read");
  }
}
