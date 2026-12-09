/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ingest;

import static io.argos.server.ingest.AgentServerStack.assertAckOk;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import io.argos.proto.v1.ProfileStep;
import io.argos.proto.v1.ServerHello;
import io.argos.proto.v1.TransactionRecord;
import io.argos.server.session.JdbcLeakEventSink;
import io.argos.server.session.ServerFeatures;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.Records;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * T-SV-360a~d (ADR-0011 C-310): JDBC resource issues through the whole server with a protocol-level
 * fake agent on real PostgreSQL and ClickHouse. The ServerHello advertises {@code jdbc_issue_step};
 * {@code TransactionRecord.jdbc_issue_flags} becomes {@code xlog.jdbc_issues}; {@code JDBC_ISSUE}
 * steps keep kind, name, target, count, held time and acquisition stack in {@code profile_step};
 * the agent event {@code JDBC_LEAK_SUSPECTED} becomes an {@code events} row. T-SEC-128 (server
 * side): a stored issue carries no bind value or raw SQL, and an event detail of another shape (one
 * that would carry SQL) is not stored.
 */
@Tag("integration")
@Tag("req:F-A03")
@Tag("req:C-310")
@Tag("req:SEC-128")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcIssueIngestIT {

  private static final String POOL = "HikariPool-1";
  private static final String DB = "postgresql://db1:5432/shop";
  private static final String SQL = "SELECT * FROM orders WHERE id = ?";
  private static final String SENTINEL = "ARGOSSEED_JDBC_4711";
  private static final List<String> FRAMES =
      List.of(
          "com.zaxxer.hikari.HikariDataSource.getConnection(HikariDataSource.java)",
          "com.shop.OrderRepository.load(OrderRepository.java)",
          "com.shop.OrderController.get(OrderController.java)");

  private AgentServerStack stack;

  @BeforeAll
  void start() {
    stack = AgentServerStack.start();
  }

  @AfterAll
  void stop() {
    if (stack != null) {
      stack.close();
    }
  }

  private static TransactionRecord tx(
      Records records, String service, int flags, boolean captured) {
    long start = records.clock().nowMs() - 2_000;
    return records
        .http(service, start, 40_000)
        .setJdbcIssueFlags(flags)
        .setProfileCaptured(captured)
        .build();
  }

  private void send(FakeAgent agent, TransactionRecord tx, List<ProfileStep> steps)
      throws Exception {
    agent.sendNewDictionaryEntries();
    assertAckOk(agent.sendTransactions(agent.batches().transactions(List.of(tx))));
    if (!steps.isEmpty()) {
      assertAckOk(
          agent.sendProfiles(
              agent.batches().profiles(List.of(agent.records().profile(tx, steps).build()))));
    }
  }

  private static String id(TransactionRecord tx) {
    return Long.toUnsignedString(tx.getTxId());
  }

  @Test
  @DisplayName(
      "T-SV-360a~c ServerHello.features has jdbc_issue_step; jdbc_issue_flags -> xlog.jdbc_issues"
          + " (0 for an agent without issues, bits beyond the six kinds dropped); JDBC_ISSUE steps ->"
          + " profile_step.type 12 with kind, name, target, count, held time and stack;"
          + " T-SEC-128 no bind value or raw SQL stored")
  void transactionsAndSteps() throws Exception {
    String appName = "it-jdbc-ingest";
    AgentTokens.IssuedToken token = stack.app(appName);
    try (FakeAgent agent = stack.connect(token, appName, appName + "-1:8080", 61)) {
      ServerHello hello = agent.serverHello().orElseThrow();
      assertThat(hello.getFeaturesList()).contains(ServerFeatures.JDBC_ISSUE_STEP);

      Records records = agent.records();
      // 1: a connection not closed and held long, with the acquisition stack.
      TransactionRecord leak = tx(records, "GET /api/jdbc/leak", 0x01 | 0x20, true);
      List<ProfileStep> leakSteps =
          List.of(
              records.dbcStep(1, 0, 2_000, POOL, DB),
              records.jdbcIssueStep(2, 1, 0, 1, POOL, DB, 1, 3_500_000, FRAMES),
              records.jdbcIssueStep(3, 1, 0, 6, POOL, DB, 1, 3_500_000, List.of()));
      // 2: a statement not closed and an excessive fetch (named after the SQL).
      TransactionRecord stmt = tx(records, "GET /api/jdbc/stmt", 0x02 | 0x10, true);
      List<ProfileStep> stmtSteps =
          List.of(
              records.sqlStep(1, 0, 1_000, 9_000, 4_000, SQL, DB, 20_000),
              records.jdbcIssueStep(2, 1, 1_000, 2, SQL, DB, 3, 0, List.of()),
              records.jdbcIssueStep(3, 1, 1_000, 5, SQL, DB, 20_000, 0, List.of()));
      // 3: no issue; 4: bits beyond the six kinds are not stored.
      TransactionRecord clean = tx(records, "GET /api/jdbc/clean", 0, false);
      TransactionRecord unknownBits = tx(records, "GET /api/jdbc/commit", 0x08 | 0xC0, false);
      send(agent, leak, leakSteps);
      send(agent, stmt, stmtSteps);
      send(agent, clean, List.of());
      send(agent, unknownBits, List.of());

      assertThat(
              stack.awaitScalar(
                  "SELECT count() FROM argos.xlog WHERE tx_id IN ("
                      + String.join(",", id(leak), id(stmt), id(clean), id(unknownBits))
                      + ")",
                  4,
                  60))
          .isEqualTo(4);
      assertThat(jdbcIssues(leak)).isEqualTo(0x21);
      assertThat(jdbcIssues(stmt)).isEqualTo(0x12);
      assertThat(jdbcIssues(clean)).isZero();
      assertThat(jdbcIssues(unknownBits)).isEqualTo(0x08);

      assertThat(
              stack.awaitScalar(
                  "SELECT count() FROM argos.profile_step WHERE type = 'JDBC_ISSUE' AND tx_id IN ("
                      + id(leak)
                      + ","
                      + id(stmt)
                      + ")",
                  4,
                  60))
          .isEqualTo(4);
      // seq, status, rows, elapsed_ms, length(stack), name (kind=text), target (kind=text)
      String pool = "pool=" + POOL;
      String db = "db_target=" + DB;
      String sql = "sql=" + SQL;
      assertThat(steps(leak))
          .containsExactly(
              List.of("2", "1", "1", "3500", "3", pool, db),
              List.of("3", "6", "1", "3500", "0", pool, db));
      assertThat(steps(stmt))
          .containsExactly(
              List.of("2", "2", "3", "0", "0", sql, db),
              List.of("3", "5", "20000", "0", "0", sql, db));
      assertThat(
              stack.scalar(
                  "SELECT toUInt8(type) FROM argos.profile_step WHERE type = 'JDBC_ISSUE' AND tx_id"
                      + " = "
                      + id(leak)
                      + " LIMIT 1"))
          .isEqualTo(12);

      // T-SEC-128: the stored steps of the issues carry no detail (bind values) and no raw SQL.
      assertThat(
              stack.scalar(
                  "SELECT count() FROM argos.profile_step WHERE type = 'JDBC_ISSUE' AND tx_id IN ("
                      + id(leak)
                      + ","
                      + id(stmt)
                      + ") AND (detail != '' OR detail_enc != '')"))
          .isZero();
    }
  }

  /** {@code xlog.jdbc_issues} of {@code tx}. */
  private long jdbcIssues(TransactionRecord tx) {
    return stack.scalar("SELECT jdbc_issues FROM argos.xlog WHERE tx_id = " + id(tx));
  }

  /**
   * The JDBC_ISSUE steps of {@code tx}: seq, status, rows, elapsed_ms, stack length and the
   * dictionary entries ({@code kind=text}) of name_id and target_id (PostgreSQL dictionary).
   */
  private List<List<String>> steps(TransactionRecord tx) throws Exception {
    List<List<String>> raw =
        stack
            .reader()
            .rows(
                "SELECT seq, status, rows, elapsed_ms, length(stack), app_id, name_id, target_id"
                    + " FROM argos.profile_step WHERE type = 'JDBC_ISSUE' AND tx_id = "
                    + id(tx)
                    + " ORDER BY seq");
    List<List<String>> out = new ArrayList<>();
    for (List<String> r : raw) {
      int app = Integer.parseInt(r.get(5));
      out.add(
          List.of(
              r.get(0),
              r.get(1),
              r.get(2),
              r.get(3),
              r.get(4),
              dictionaryKind(app, Long.parseUnsignedLong(r.get(6))),
              dictionaryKind(app, Long.parseUnsignedLong(r.get(7)))));
    }
    return out;
  }

  /** {@code kind=text} of a dictionary key, waiting up to 30 s for the text to be stored. */
  private String dictionaryKind(int appId, long key) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (true) {
      try (Connection c = stack.env.connect(PgAccount.APP);
          PreparedStatement st =
              c.prepareStatement(
                  "SELECT kind::text, text FROM argos.dictionary WHERE app_id = ? AND hash64 = ?")) {
        st.setInt(1, appId);
        st.setLong(2, key);
        try (ResultSet rs = st.executeQuery()) {
          if (rs.next()) {
            return rs.getString(1) + "=" + rs.getString(2);
          }
        }
      }
      if (System.nanoTime() > deadline) {
        return "missing";
      }
      TimeUnit.MILLISECONDS.sleep(250);
    }
  }

  @Test
  @DisplayName(
      "T-SV-360d JDBC_LEAK_SUSPECTED -> one events row jdbc_leak_suspected {pool, held_s, count};"
          + " T-SEC-128 a detail of another shape (SQL text) is not stored")
  void leakEvent() throws Exception {
    String appName = "it-jdbc-event";
    AgentTokens.IssuedToken token = stack.app(appName);
    int appId = token.appId();
    try (FakeAgent agent = stack.connect(token, appName, appName + "-1:8080", 62)) {
      agent.sendEvent(
          AgentEvent.newBuilder()
              .setType(AgentEventType.JDBC_LEAK_SUSPECTED)
              .setModule("jdbc")
              .setDetail(SENTINEL + " " + SQL)
              .setAtMs(agent.records().clock().nowMs())
              .build());
      agent.sendEvent(
          AgentEvent.newBuilder()
              .setType(AgentEventType.JDBC_LEAK_SUSPECTED)
              .setModule("jdbc")
              .setDetail(POOL + " held=75s count=2")
              .setAtMs(agent.records().clock().nowMs())
              .build());
      assertThat(AgentServerStack.await(() -> events(appId).size(), 1, 30)).isEqualTo(1);
      // The detail of another shape is dropped before the one-a-minute bound: the valid event
      // that follows is the stored one, with the pool, held time and count only (11 §4.2).
      List<String> details = events(appId);
      assertThat(details).hasSize(1);
      assertThat(details.get(0))
          .contains("\"pool\": \"" + POOL + "\"")
          .contains("\"held_s\": 75")
          .contains("\"count\": 2");
      assertThat(allEventText(appId)).doesNotContain(SENTINEL).doesNotContain("orders");
    }
  }

  /** The detail JSON of the {@code jdbc_leak_suspected} events of {@code appId}. */
  private List<String> events(int appId) {
    List<String> out = new ArrayList<>();
    try (Connection c = stack.env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement(
                "SELECT detail::text FROM argos.events WHERE app_id = ? AND type = ? ORDER BY ts")) {
      st.setInt(1, appId);
      st.setString(2, JdbcLeakEventSink.TYPE);
      try (ResultSet rs = st.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  /** Title and detail of every event of {@code appId}. */
  private String allEventText(int appId) throws SQLException {
    StringBuilder b = new StringBuilder();
    try (Connection c = stack.env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement(
                "SELECT coalesce(title, ''), coalesce(detail::text, '') FROM argos.events"
                    + " WHERE app_id = ?")) {
      st.setInt(1, appId);
      try (ResultSet rs = st.executeQuery()) {
        while (rs.next()) {
          b.append(rs.getString(1)).append('\n').append(rs.getString(2)).append('\n');
        }
      }
    }
    return b.toString();
  }
}
