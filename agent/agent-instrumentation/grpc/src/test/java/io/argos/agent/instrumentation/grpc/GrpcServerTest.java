/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.grpc.GrpcFixtures;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.config.HttpSettings;
import io.argos.agent.core.trace.Transaction;
import java.io.IOException;
import java.util.Collections;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-084e~f, j (unit part, ADR-0010 C-281 (3)): real grpc-java server calls (1.36.0 in {@code
 * test}, 1.85.1 in {@code testLatest}) over the in-process transport on the server's own executor
 * threads, with the module installed as the agent installs it and the real tracer. Each call is
 * made inside a client transaction of the test thread, so that the server transaction is found by
 * its adopted trace id.
 */
@Tag("req:F-A37")
@Timeout(60)
class GrpcServerTest extends GrpcTestSupport {
  static final String NAME = "grpc-server-test";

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
  void resetHandler() {
    GrpcFixtures.handlerContext = null;
  }

  @AfterAll
  static void stopServer() throws InterruptedException {
    GrpcFixtures.close(channel);
    GrpcFixtures.stop(server);
  }

  @Test
  @DisplayName(
      "T-AG-084e a server call is one HTTP transaction 'GRPC /demo.Greeter/SayHello' (method GRPC,"
          + " path /demo.Greeter/SayHello, status 200) that adopts the caller's traceparent and is"
          + " current in the service method on the server's thread")
  void unaryTransaction() throws InterruptedException {
    TraceContext client = beginHttp("/caller");
    String[] result = GrpcFixtures.blocking(channel, "SayHello", "kim", 0, null);
    end(client);
    assertThat(result[1]).isEqualTo("OK");

    Transaction tx = server("GRPC /demo.Greeter/SayHello", client);
    TraceContext ctx = tx.context();
    assertThat(ctx.kind).isEqualTo(Kind.HTTP);
    assertThat(ctx.serviceFixed).isTrue();
    assertThat(tx.httpMethod()).isEqualTo("GRPC");
    assertThat(tx.path()).isEqualTo("/demo.Greeter/SayHello");
    assertThat(ctx.status).isEqualTo(200);
    assertThat(ctx.error).isFalse();
    assertThat(tx.errorClass()).isNull();
    assertThat(ctx.parentSpanId).isEqualTo(client.spanId);
    assertThat(GrpcFixtures.handlerContext).isSameAs(ctx);
  }

  @Test
  @DisplayName(
      "T-AG-084f a non-OK status gives the HTTP status of C-281 (3); a 5xx one is an error with the"
          + " error class grpc.<CODE> and the description as message, a 4xx one keeps the status"
          + " only and is no error")
  void statusMapping() throws InterruptedException {
    String[][] cases = {
      // The whole table is GrpcStatusTest's; here one code per class of status, end to end.
      {"NOT_FOUND", "404"}, {"RESOURCE_EXHAUSTED", "429"}, {"UNAVAILABLE", "503"}
    };
    for (String[] c : cases) {
      TraceContext client = beginHttp("/fail-" + c[0]);
      String[] result = GrpcFixtures.blocking(channel, "Fail", c[0], 0, null);
      end(client);
      assertThat(result[1]).isEqualTo(c[0]);
      Transaction tx = server("GRPC /demo.Greeter/Fail", client);
      int status = Integer.parseInt(c[1]);
      assertThat(tx.context().status).as(c[0]).isEqualTo(status);
      if (status >= 500) {
        assertThat(tx.context().error).as(c[0]).isTrue();
        assertThat(tx.errorClass()).isEqualTo("grpc." + c[0]);
        assertThat(tx.errorMessage()).isEqualTo("failed " + c[0]);
      } else {
        assertThat(tx.context().error).as(c[0]).isFalse();
        assertThat(tx.errorClass()).as(c[0]).isNull();
        assertThat(tx.errorMessage()).as(c[0]).isNull();
        assertThat(stepsOf(tx, StepType.ERROR)).as(c[0]).isEmpty();
      }
    }
  }

  @Test
  @DisplayName(
      "T-AG-084f a service method that throws ends the transaction with 500 grpc.UNKNOWN, the"
          + " exception's message and its stack as ERROR step; the client gets UNKNOWN")
  void exception() throws InterruptedException {
    TraceContext client = beginHttp("/throw");
    String[] result = GrpcFixtures.blocking(channel, "Throw", "t", 0, null);
    end(client);
    assertThat(result[1]).isEqualTo("UNKNOWN");

    Transaction tx = server("GRPC /demo.Greeter/Throw", client);
    assertThat(tx.context().status).isEqualTo(500);
    assertThat(tx.errorClass()).isEqualTo("grpc.UNKNOWN");
    assertThat(tx.errorMessage()).isEqualTo("boom t");
    assertThat(stepsOf(tx, StepType.ERROR)).hasSize(1);
  }

  @Test
  @DisplayName(
      "T-AG-084f a call whose deadline passes while the service method runs ends with 504"
          + " grpc.DEADLINE_EXCEEDED, not with the status the method closes with afterwards")
  void deadline() throws InterruptedException {
    TraceContext client = beginHttp("/deadline");
    String[] result = GrpcFixtures.blocking(channel, "Slow", "500", 100, null);
    end(client);
    assertThat(result[1]).isEqualTo("DEADLINE_EXCEEDED");

    Transaction tx = server("GRPC /demo.Greeter/Slow", client);
    assertThat(tx.context().status).isEqualTo(504);
    assertThat(tx.errorClass()).isEqualTo("grpc.DEADLINE_EXCEEDED");
  }

  @Test
  @DisplayName(
      "T-AG-084e a server-streaming and a client-streaming call are one transaction each, from"
          + " start to close")
  void streaming() throws InterruptedException {
    TraceContext client = beginHttp("/streams");
    String[] stream = GrpcFixtures.serverStream(channel, 4);
    String[] collect = GrpcFixtures.clientStream(channel, 6);
    end(client);
    assertThat(stream[0]).isEqualTo("4");
    assertThat(collect[0]).isEqualTo("6");

    Transaction streamed = server("GRPC /demo.Greeter/StreamHellos", client);
    Transaction collected = server("GRPC /demo.Greeter/Collect", client);
    assertThat(streamed.context().status).isEqualTo(200);
    assertThat(collected.context().status).isEqualTo(200);
    assertThat(collected.context().error).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-084j the request exclusion rules apply to method GRPC and the path: an excluded call"
          + " records no transaction")
  void ignoreRules() throws InterruptedException {
    tracer.setIgnoreRules(
        HttpSettings.ignoreRules(
            AgentConfig.of(
                Collections.singletonMap("instrumentation.ignore-paths", "/demo.Greeter/Say*"))));
    TraceContext client = beginHttp("/ignored");
    String[] result = GrpcFixtures.blocking(channel, "SayHello", "skip", 0, null);
    end(client);
    assertThat(result[1]).isEqualTo("OK");
    Thread.sleep(300);
    assertThat(
            find(
                t ->
                    "GRPC /demo.Greeter/SayHello".equals(t.context().serviceName)
                        && t.context().traceIdLo == client.traceIdLo))
        .isNull();
    assertThat(GrpcFixtures.handlerContext).isNull();
  }
}
