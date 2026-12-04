/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.grpc.GrpcFixtures;
import io.argos.agent.bootstrap.FailureKind;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.Transaction;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-084i (unit part, ADR-0010 C-281 (3)): client and server over a real Netty transport on
 * loopback (grpc-java 1.85.1 and Netty 4.1 in {@code testLatest}; {@code test} has no network
 * transport and skips): the server transaction joins the client's trace through the {@code
 * traceparent} metadata on the wire, and a refused connection is CONNECT_FAIL.
 */
@Tag("req:F-A37")
@Timeout(60)
class GrpcNettyTest extends GrpcTestSupport {
  private static Object server;
  private static Object channel;
  private static int port;

  @BeforeAll
  static void startServer() throws IOException {
    Assumptions.assumeTrue(
        GrpcFixtures.networkTransport(),
        "no network transport on the class path of the " + line() + " line (testLatest has Netty)");
    port = freePort();
    server = GrpcFixtures.startNetty(port);
    channel = GrpcFixtures.plainChannel("127.0.0.1", port);
    // Class loading and the first connection outside any test's time (no tracer yet: no record).
    GrpcFixtures.blocking(channel, "SayHello", "warm-up", 5000, null);
  }

  @AfterAll
  static void stopServer() throws InterruptedException {
    GrpcFixtures.close(channel);
    GrpcFixtures.stop(server);
  }

  private static int freePort() throws IOException {
    try (ServerSocket free = new ServerSocket()) {
      free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      return free.getLocalPort();
    }
  }

  @Test
  @DisplayName(
      "T-AG-084i over Netty the client step is grpc://127.0.0.1:<port> and the server transaction"
          + " is a child of the calling transaction in the same trace, with the client's address")
  void joinedTrace() throws InterruptedException {
    TraceContext client = beginHttp("/netty");
    String[] result = GrpcFixtures.blocking(channel, "SayHello", "net", 5000, null);
    Transaction caller = end(client);
    assertThat(result[1]).isEqualTo("OK");

    List<Integer> calls = stepsOf(caller, StepType.HTTP);
    assertThat(calls).hasSize(1);
    assertThat(dictionary.text(caller.steps().nameId(calls.get(0))))
        .isEqualTo("grpc://127.0.0.1:" + port);
    Transaction tx = server("GRPC /demo.Greeter/SayHello", client);
    assertThat(tx.context().parentSpanId).isEqualTo(client.spanId);
    assertThat(tx.context().status).isEqualTo(200);
    assertThat(tx.remoteIp()).isNotNull();
  }

  @Test
  @DisplayName(
      "T-AG-084i a refused connection (UNAVAILABLE caused by a ConnectException) is CONNECT_FAIL")
  void connectFail() throws IOException, InterruptedException {
    Object refused = GrpcFixtures.plainChannel("127.0.0.1", freePort());
    try {
      TraceContext ctx = beginHttp("/refused");
      String[] result = GrpcFixtures.blocking(refused, "SayHello", "x", 5000, null);
      Transaction tx = end(ctx);
      assertThat(result[1]).isEqualTo("UNAVAILABLE");
      assertThat(result[2]).as("cause class").contains("ConnectException");
      List<Integer> calls = stepsOf(tx, StepType.HTTP);
      assertThat(calls).hasSize(1);
      assertThat(tx.steps().failure(calls.get(0))).isEqualTo(FailureKind.CONNECT_FAIL);
      assertThat(tx.steps().status(calls.get(0))).isEqualTo(503);
    } finally {
      GrpcFixtures.close(refused);
    }
  }
}
