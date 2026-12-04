/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.grpc.GrpcFixtures;
import io.argos.agent.bootstrap.FailureKind;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.config.HttpSettings;
import io.argos.agent.core.trace.Transaction;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-084a~d (unit part, ADR-0010 C-281 (3)): real grpc-java client calls (1.36.0 in {@code test},
 * 1.85.1 in {@code testLatest}) over the in-process transport to a real server, with the module
 * installed as the agent installs it and the real tracer.
 */
@Tag("req:F-A37")
@Timeout(60)
class GrpcClientTest extends GrpcTestSupport {
  static final String NAME = "grpc-client-test";
  static final String OWN = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  private static Object server;
  private static Object channel;

  @BeforeAll
  static void startServer() throws IOException {
    server = GrpcFixtures.startInProcess(NAME);
    channel = GrpcFixtures.inProcessChannel(NAME);
    // Class loading and the first call's setup outside any test's time (no tracer yet: no record).
    GrpcFixtures.blocking(channel, "SayHello", "warm-up", 0, null);
  }

  @BeforeEach
  void resetSeen() {
    GrpcFixtures.seenTraceparent = null;
    GrpcFixtures.seenTracestate = null;
  }

  @AfterAll
  static void stopServer() throws InterruptedException {
    GrpcFixtures.close(channel);
    GrpcFixtures.stop(server);
  }

  /** The one external-call step of {@code tx}. */
  private static int onlyCall(Transaction tx) {
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).as("external-call steps").hasSize(1);
    return calls.get(0);
  }

  @Test
  @DisplayName(
      "T-AG-084a a blocking unary call is one external-call step of grpc://<authority>, operation ="
          + " the full method name, status 200; the server receives the transaction's traceparent;"
          + " the call counts in the transaction's external calls")
  void blockingUnary() {
    TraceContext ctx = beginHttp("/orders");
    String[] result = GrpcFixtures.blocking(channel, "SayHello", "kim", 0, null);
    Transaction tx = end(ctx);

    assertThat(result).containsExactly("hello kim", "OK", null);
    int seq = onlyCall(tx);
    assertThat(dictionary.text(tx.steps().nameId(seq))).isEqualTo("grpc://localhost");
    assertThat(tx.steps().detail(seq)).isEqualTo("demo.Greeter/SayHello");
    assertThat(tx.steps().status(seq)).isEqualTo(200);
    assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.NONE);
    assertThat(tx.steps().error(seq)).isFalse();
    assertThat(GrpcFixtures.seenTraceparent).startsWith(traceparentOf(ctx).substring(0, 53));
    assertThat(GrpcFixtures.seenTracestate)
        .as("no tracestate without an argos-state host")
        .isNull();
    assertThat(ctx.extCount).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-AG-084a future and async stubs: one step each, closed when the call closes on a grpc"
          + " thread, in the transaction that made the call")
  void futureAndAsync() throws InterruptedException {
    TraceContext ctx = beginHttp("/async");
    String[] future = GrpcFixtures.future(channel, "SayHello", "lee");
    String[] async = GrpcFixtures.async(channel, "SayHello", "park");
    Transaction tx = end(ctx);

    assertThat(future[1]).isEqualTo("OK");
    assertThat(async[1]).isEqualTo("OK");
    assertThat(async[3]).as("completing thread").isNotEqualTo(Thread.currentThread().getName());
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    for (int seq : calls) {
      assertThat(tx.steps().detail(seq)).isEqualTo("demo.Greeter/SayHello");
      assertThat(tx.steps().isClosed(seq)).isTrue();
      assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.NONE);
    }
  }

  @Test
  @DisplayName(
      "T-AG-084a outside a transaction a call records no step and sets no header; a builder that"
          + " builds two channels gets the agent's interceptor once")
  void outsideTransactionAndReusedBuilder() throws InterruptedException {
    String[] result = GrpcFixtures.blocking(channel, "SayHello", "x", 0, null);
    assertThat(result[1]).isEqualTo("OK");
    assertThat(GrpcFixtures.seenTraceparent).isNull();
    // The server's transaction starts a new trace: no client context was sent.
    await(
        t ->
            "GRPC /demo.Greeter/SayHello".equals(t.context().serviceName)
                && t.context().parentSpanId == 0,
        1);

    Object[] channels = GrpcFixtures.twoChannelsFromOneBuilder(NAME);
    try {
      TraceContext ctx = beginHttp("/reused");
      GrpcFixtures.blocking(channels[1], "SayHello", "y", 0, null);
      Transaction tx = end(ctx);
      onlyCall(tx);
    } finally {
      GrpcFixtures.close(channels[0]);
      GrpcFixtures.close(channels[1]);
    }
  }

  @Test
  @DisplayName(
      "T-AG-084b DEADLINE_EXCEEDED fails the step as TIMEOUT (504), another code as OTHER with the"
          + " code in the operation; the status reaches the application unchanged")
  void failures() {
    TraceContext ctx = beginHttp("/failures");
    String[] deadline = GrpcFixtures.blocking(channel, "Slow", "1500", 150, null);
    String[] notFound = GrpcFixtures.blocking(channel, "Fail", "NOT_FOUND", 0, null);
    Transaction tx = end(ctx);

    assertThat(deadline[1]).isEqualTo("DEADLINE_EXCEEDED");
    assertThat(notFound[1]).isEqualTo("NOT_FOUND");
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    int slow = calls.get(0);
    assertThat(tx.steps().failure(slow)).isEqualTo(FailureKind.TIMEOUT);
    assertThat(tx.steps().status(slow)).isEqualTo(504);
    assertThat(tx.steps().error(slow)).isTrue();
    assertThat(tx.steps().detail(slow)).isEqualTo("demo.Greeter/Slow DEADLINE_EXCEEDED");
    int fail = calls.get(1);
    assertThat(tx.steps().failure(fail)).isEqualTo(FailureKind.OTHER);
    assertThat(tx.steps().status(fail)).isEqualTo(404);
    assertThat(tx.steps().detail(fail)).isEqualTo("demo.Greeter/Fail NOT_FOUND");
  }

  @Test
  @DisplayName(
      "T-AG-084b UNAVAILABLE without a connection failure (no in-process server of that name) is"
          + " OTHER")
  void unavailableWithoutConnectFailure() throws InterruptedException {
    Object missing = GrpcFixtures.inProcessChannel("grpc-nobody-listens");
    try {
      TraceContext ctx = beginHttp("/unavailable");
      String[] result = GrpcFixtures.blocking(missing, "SayHello", "z", 2000, null);
      Transaction tx = end(ctx);
      assertThat(result[1]).isEqualTo("UNAVAILABLE");
      int seq = onlyCall(tx);
      assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.OTHER);
      assertThat(tx.steps().status(seq)).isEqualTo(503);
      assertThat(tx.steps().detail(seq)).isEqualTo("demo.Greeter/SayHello UNAVAILABLE");
    } finally {
      GrpcFixtures.close(missing);
    }
  }

  @Test
  @DisplayName(
      "T-AG-084c propagation rules: exclude-hosts sets no header (the step is still recorded); the"
          + " application's own traceparent is kept and named in the operation; an argos tracestate"
          + " entry only for an argos-state host")
  void propagationRules() {
    Map<String, String> excluded = new HashMap<String, String>();
    excluded.put("propagation.exclude-hosts", "localhost");
    tracer.setPropagation(HttpSettings.propagation(AgentConfig.of(excluded)));
    TraceContext none = beginHttp("/excluded");
    GrpcFixtures.blocking(channel, "SayHello", "a", 0, null);
    Transaction noneTx = end(none);
    assertThat(GrpcFixtures.seenTraceparent).isNull();
    assertThat(GrpcFixtures.seenTracestate).isNull();
    onlyCall(noneTx);

    tracer.setPropagation(HttpSettings.propagation(AgentConfig.of(new HashMap<String, String>())));
    TraceContext preserve = beginHttp("/preserve");
    GrpcFixtures.blocking(channel, "SayHello", "b", 0, OWN);
    Transaction preserved = end(preserve);
    assertThat(GrpcFixtures.seenTraceparent).isEqualTo(OWN);
    assertThat(preserved.steps().detail(onlyCall(preserved)))
        .isEqualTo("demo.Greeter/SayHello " + OWN);

    tracer.setSessionIds(0x2a, 0x7);
    Map<String, String> argosState = new HashMap<String, String>();
    argosState.put("propagation.argos-state.hosts", "localhost");
    tracer.setPropagation(HttpSettings.propagation(AgentConfig.of(argosState)));
    TraceContext stated = beginHttp("/state");
    GrpcFixtures.blocking(channel, "SayHello", "c", 0, null);
    end(stated);
    assertThat(GrpcFixtures.seenTracestate).startsWith("argos=2a:7:");
  }

  @Test
  @DisplayName(
      "T-AG-084d a server-streaming and a client-streaming call are one step each, closed at the"
          + " end of the stream, with the message counts in the operation")
  void streaming() throws InterruptedException {
    TraceContext ctx = beginHttp("/streams");
    String[] server = GrpcFixtures.serverStream(channel, 5);
    String[] client = GrpcFixtures.clientStream(channel, 3);
    Transaction tx = end(ctx);

    assertThat(server).containsExactly("5", "OK", null);
    assertThat(client).containsExactly("3", "OK", null);
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    assertThat(tx.steps().detail(calls.get(0)))
        .isEqualTo("demo.Greeter/StreamHellos (sent 1, received 5)");
    assertThat(tx.steps().detail(calls.get(1)))
        .isEqualTo("demo.Greeter/Collect (sent 3, received 1)");
    assertThat(tx.steps().failure(calls.get(0))).isEqualTo(FailureKind.NONE);
  }
}
