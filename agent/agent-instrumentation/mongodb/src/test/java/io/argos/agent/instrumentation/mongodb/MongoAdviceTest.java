/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.mongodb.MongoFixtures;
import io.argos.agent.bootstrap.FailureKind;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.Transaction;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-083a~e (unit part, ADR-0010 C-281 (1)): the real MongoDB sync driver (4.0.6 in {@code test},
 * 5.8.1 in {@code testModern}) against {@link FakeMongoServer}, with the module installed by the
 * core's installer and the real tracer.
 */
@Tag("req:F-A37")
@Timeout(60)
class MongoAdviceTest extends MongoTestSupport {
  /** A value that must never leave the application (filters and documents are not read). */
  static final String SENTINEL = "ARGOS_SEED_MONGO_7f3a9";

  private static FakeMongoServer server;
  private static Object client;

  @BeforeAll
  static void start() throws IOException {
    installed();
    server = new FakeMongoServer();
    client = MongoFixtures.client(server.port(), 2_000, 500);
  }

  @AfterAll
  static void stop() throws IOException {
    if (client != null) {
      MongoFixtures.close(client);
    }
    if (server != null) {
      server.close();
    }
  }

  @Test
  @DisplayName(
      "T-AG-083a: each command is one external-call step and statistic of mongodb://host:port"
          + " (the server the command went to) with the operation '<command> <collection>'")
  void commandSteps() {
    TraceContext ctx = beginHttp("/orders");
    assertThat(MongoFixtures.insert(client, "orders", "alice")).isEqualTo("ok");
    assertThat(MongoFixtures.find(client, "orders", "alice")).isEqualTo("ok");
    assertThat(MongoFixtures.ping(client)).isEqualTo("ok");
    Transaction tx = end(ctx);

    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    List<String> operations = new ArrayList<String>();
    for (int seq : calls) {
      assertThat(dictionary.text(tx.steps().nameId(seq)))
          .isEqualTo("mongodb://127.0.0.1:" + server.port());
      assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.NONE);
      operations.add(tx.steps().detail(seq));
    }
    assertThat(operations).containsExactly("insert orders", "find orders", "ping");
    assertThat(ctx.extCount).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-AG-083b: filter values and document values are never read: the sentinel appears in no"
          + " step detail and no dictionary text")
  void noValues() {
    TraceContext ctx = beginHttp("/sentinel");
    MongoFixtures.insert(client, "customers", SENTINEL);
    MongoFixtures.find(client, "customers", SENTINEL);
    Transaction tx = end(ctx);
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    for (int seq = 0; seq < tx.steps().size(); seq++) {
      assertThat(String.valueOf(tx.steps().detail(seq))).doesNotContain(SENTINEL);
      assertThat(String.valueOf(dictionary.text(tx.steps().nameId(seq)))).doesNotContain(SENTINEL);
    }
  }

  @Test
  @DisplayName(
      "T-AG-083c: a server error fails the step (OTHER), a socket read timeout is TIMEOUT; the"
          + " driver's exception reaches the application unchanged")
  void failures() {
    TraceContext ctx = beginHttp("/failures");
    assertThat(MongoFixtures.count(client, "fails")).isEqualTo("com.mongodb.MongoCommandException");
    assertThat(MongoFixtures.find(client, "slow", "x"))
        .isEqualTo("com.mongodb.MongoSocketReadTimeoutException");
    Transaction tx = end(ctx);
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    assertThat(tx.steps().detail(calls.get(0))).isEqualTo("count fails");
    assertThat(tx.steps().failure(calls.get(0))).isEqualTo(FailureKind.OTHER);
    assertThat(tx.steps().detail(calls.get(1))).isEqualTo("find slow");
    assertThat(tx.steps().failure(calls.get(1))).isEqualTo(FailureKind.TIMEOUT);
  }

  @Test
  @DisplayName(
      "T-AG-083c: with no reachable server the operation sends no command; each wait for a server"
          + " that times out is one failed step '(server selection)' of the first seed host,"
          + " CONNECT_FAIL")
  void serverSelectionFailure() throws IOException {
    int closed;
    try (ServerSocket free = new ServerSocket()) {
      free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      closed = free.getLocalPort();
    }
    Object unreachable = MongoFixtures.client(closed, 300, 300);
    try {
      TraceContext ctx = beginHttp("/down");
      assertThat(MongoFixtures.find(unreachable, "orders", "x"))
          .isEqualTo("com.mongodb.MongoTimeoutException");
      Transaction tx = end(ctx);
      List<Integer> calls = stepsOf(tx, StepType.HTTP);
      System.out.println("[c281-mongo-selection] steps " + calls.size());
      // One per wait that timed out: 4.x waits once (the implicit session's cluster check), 5.x
      // may wait for the session check and for the operation's own selection.
      assertThat(calls).hasSizeBetween(1, 2);
      for (int seq : calls) {
        assertThat(dictionary.text(tx.steps().nameId(seq)))
            .isEqualTo("mongodb://127.0.0.1:" + closed);
        assertThat(tx.steps().detail(seq)).isEqualTo("(server selection)");
        assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.CONNECT_FAIL);
      }
      assertThat(ctx.extCount).isEqualTo(calls.size());
    } finally {
      MongoFixtures.close(unreachable);
    }
  }

  @Test
  @DisplayName(
      "T-AG-083d: one listener per client: settings built twice or copied keep one agent"
          + " listener; the application's own listener stays and still sees every command")
  void oneListener() {
    assertThat(MongoFixtures.listenerCounts(server.port())).containsExactly(1, 1, 1);
    Object own = MongoFixtures.clientWithAppListener(server.port());
    try {
      int before = MongoFixtures.APP_LISTENER_COMMANDS.get();
      TraceContext ctx = beginHttp("/own");
      MongoFixtures.ping(own);
      Transaction tx = end(ctx);
      assertThat(stepsOf(tx, StepType.HTTP)).hasSize(1);
      assertThat(MongoFixtures.APP_LISTENER_COMMANDS.get()).isEqualTo(before + 1);
    } finally {
      MongoFixtures.close(own);
    }
  }

  @Test
  @DisplayName(
      "T-AG-083e: outside a transaction and with the module switched off a command records"
          + " nothing")
  void outsideAndDisabled() {
    int before = ended.size();
    assertThat(MongoFixtures.find(client, "orders", "x")).isEqualTo("ok");
    assertThat(ended).hasSize(before);

    control().setModuleState(MongoModule.MODULE_ID, ModuleHealth.DISABLED_BY_REMOTE);
    TraceContext ctx = beginHttp("/off");
    MongoFixtures.find(client, "orders", "x");
    Transaction tx = end(ctx);
    assertThat(stepsOf(tx, StepType.HTTP)).isEmpty();
  }
}
