/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.baseline.TransformList;
import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.export.TransactionRecord;
import io.argos.agent.testing.launcher.AppLauncher;
import io.argos.agent.testing.launcher.HttpResult;
import io.argos.agent.testing.launcher.Jdk;
import io.argos.agent.testing.launcher.RunningApp;
import io.argos.agent.testing.launcher.SampleApp;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-084k, l (ADR-0010 C-281 (3), F-A37): two shop-grpc JVMs with the release agent jar, each
 * over gRPC to its own TLS {@link FakeCollector}: A's gRPC client calls B's gRPC server (grpc-java
 * 1.85.1 on Netty 4.2). Checks the client step and statistic of {@code grpc://127.0.0.1:<port>} in
 * A's HTTP transaction and B's server transaction {@code GRPC /demo.Greeter/<Method>} in the same
 * trace (blocking, future and async stubs, server streaming), DEADLINE_EXCEEDED (A: TIMEOUT, B:
 * 504) and UNAVAILABLE of a refused connection (CONNECT_FAIL), the status mapping of a failed call,
 * and that the agent's own relocated gRPC session (to the collector) is never instrumented. Runs
 * for the first {@code shop-grpc} combination of {@code -Pagent.e2e} (none in the default matrix:
 * skipped with the reason). Agent logs are kept as {@code c281-grpc-*} in {@code
 * argos.test.reportDir}.
 */
@Tag("req:F-A37")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GrpcE2eTest {
  static final String APP = "shop-grpc";
  static final Duration WAIT = Duration.ofSeconds(60);

  private FakeCollector collectorA;
  private FakeCollector collectorB;
  private RunningApp client;
  private RunningApp server;
  private int grpcPort;
  private String grpcHost;
  private Path workDir;

  @BeforeAll
  void start() throws Exception {
    String combo = combo();
    Assumptions.assumeTrue(
        combo != null,
        "no "
            + APP
            + " combination in -Pagent.e2e (the default matrix has none), e.g."
            + " -Pagent.e2e=shop-grpc@21");
    int jdk = Integer.parseInt(combo.substring(combo.indexOf('@') + 1));
    grpcPort = freePort();
    grpcHost = "grpc://127.0.0.1:" + grpcPort;
    workDir = Files.createTempDirectory("c281-grpc-");
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("sampling.profile.normal-rate", "1.0");

    collectorB = FakeCollector.builder().tls(true).start();
    AppLauncher serverLauncher =
        AppLauncher.of(SampleApp.named(APP), Jdk.of(jdk))
            .withEnv("SAMPLE_GRPC_PORT", String.valueOf(grpcPort))
            .workDir(workDir.resolve("b"))
            .readyTimeout(Duration.ofMinutes(4))
            .withAgent(Path.of(required("argos.test.releaseAgentJar")), settings);
    serverLauncher.collector(collectorB);
    server = serverLauncher.start(Duration.ofMinutes(4));

    collectorA = FakeCollector.builder().tls(true).start();
    AppLauncher clientLauncher =
        AppLauncher.of(SampleApp.named(APP), Jdk.of(jdk))
            .withEnv("SAMPLE_GRPC_TARGET", "127.0.0.1:" + grpcPort)
            .workDir(workDir.resolve("a"))
            .readyTimeout(Duration.ofMinutes(4))
            .withAgent(Path.of(required("argos.test.releaseAgentJar")), settings);
    clientLauncher.collector(collectorA);
    client = clientLauncher.start(Duration.ofMinutes(4));
    System.out.println(
        "[c281-grpc] "
            + combo
            + ": A port "
            + client.port()
            + " -> B port "
            + server.port()
            + ", gRPC "
            + grpcHost);
    awaitSession(client, collectorA);
    awaitSession(server, collectorB);
  }

  private static void awaitSession(RunningApp app, FakeCollector collector)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (collector.batches().isEmpty()
        && !app.agentLog().contains("collector session established")) {
      assertThat(System.nanoTime() < deadline && app.isAlive())
          .as("collector session within 60 s\n%s", app.describe())
          .isTrue();
      Thread.sleep(100);
    }
  }

  @AfterAll
  void stop() {
    try {
      for (RunningApp app : new RunningApp[] {client, server}) {
        if (app != null) {
          app.close();
        }
      }
      keepEvidence();
    } finally {
      for (FakeCollector collector : new FakeCollector[] {collectorA, collectorB}) {
        if (collector != null) {
          collector.close();
        }
      }
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-AG-084k a blocking unary call from A is an external-call step of grpc://127.0.0.1:<port>"
          + " (operation demo.Greeter/SayHello) and B's call an HTTP transaction 'GRPC"
          + " /demo.Greeter/SayHello' (method GRPC, status 200) in the same trace, child of A's"
          + " transaction; the call is in A's external-call statistics")
  void unaryAcrossJvms() throws Exception {
    assertThat(call(client, "/api/grpc/unary?name=kim").body()).contains("\"code\":\"OK\"");
    TransactionRecord caller = awaitOne(client, t -> "/api/grpc/unary".equals(t.path()));
    List<TransactionRecord.StepRecord> calls = grpcSteps(caller);
    assertThat(calls).as("gRPC steps of %s", caller.steps()).hasSize(1);
    assertThat(calls.get(0).detail()).isEqualTo("demo.Greeter/SayHello");
    assertThat(calls.get(0).error()).isFalse();
    assertThat(calls.get(0).status()).isEqualTo(200);

    TransactionRecord callee =
        awaitOne(
            server,
            t ->
                "GRPC /demo.Greeter/SayHello".equals(t.service())
                    && caller.traceId().equals(t.traceId()));
    System.out.println("[c281-grpc-unary] A " + caller.traceId() + " B " + callee.traceId());
    assertThat(callee.kind()).isEqualTo("HTTP");
    assertThat(callee.httpMethod()).isEqualTo("GRPC");
    assertThat(callee.path()).isEqualTo("/demo.Greeter/SayHello");
    assertThat(callee.status()).isEqualTo(200);
    assertThat(callee.error()).isFalse();
    assertThat(callee.field("incoming_trace")).isEqualTo(true);
    assertThat(callee.field("parent_span_id")).isEqualTo(caller.field("span_id"));
    assertThat(awaitExtHost(client, grpcHost)).contains(grpcHost);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-AG-084k future and async stubs: one step each in A's transaction, closed when the call"
          + " closes on a gRPC thread; B has one transaction per call")
  void futureAndAsync() throws Exception {
    call(client, "/api/grpc/future?name=lee");
    String async = call(client, "/api/grpc/async?name=park").body();
    assertThat(async).contains("\"code\":\"OK\"");
    for (String path : List.of("/api/grpc/future", "/api/grpc/async")) {
      TransactionRecord caller = awaitOne(client, t -> path.equals(t.path()));
      assertThat(grpcSteps(caller)).as(path).hasSize(1);
      assertThat(grpcSteps(caller).get(0).detail()).isEqualTo("demo.Greeter/SayHello");
      awaitOne(
          server,
          t ->
              "GRPC /demo.Greeter/SayHello".equals(t.service())
                  && caller.traceId().equals(t.traceId()));
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-AG-084k a server-streaming call of 5 responses is one step in A (operation with the"
          + " message counts) and one transaction in B")
  void serverStreaming() throws Exception {
    assertThat(call(client, "/api/grpc/stream?count=5").body()).contains("\"received\":5");
    TransactionRecord caller = awaitOne(client, t -> "/api/grpc/stream".equals(t.path()));
    List<TransactionRecord.StepRecord> calls = grpcSteps(caller);
    assertThat(calls).hasSize(1);
    assertThat(calls.get(0).detail()).isEqualTo("demo.Greeter/StreamHellos (sent 1, received 5)");
    List<TransactionRecord> callees =
        awaitAtLeast(
            server,
            t ->
                "GRPC /demo.Greeter/StreamHellos".equals(t.service())
                    && caller.traceId().equals(t.traceId()),
            1);
    assertThat(callees).hasSize(1);
    assertThat(callees.get(0).status()).isEqualTo(200);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-AG-084k DEADLINE_EXCEEDED: A's step fails as TIMEOUT (504), B's transaction ends 504 with"
          + " error class grpc.DEADLINE_EXCEEDED")
  void deadline() throws Exception {
    assertThat(call(client, "/api/grpc/deadline?ms=1500&deadline=200").body())
        .contains("\"code\":\"DEADLINE_EXCEEDED\"");
    TransactionRecord caller = awaitOne(client, t -> "/api/grpc/deadline".equals(t.path()));
    List<TransactionRecord.StepRecord> calls = grpcSteps(caller);
    assertThat(calls).hasSize(1);
    assertThat(calls.get(0).error()).isTrue();
    assertThat(calls.get(0).field("failure")).isEqualTo("TIMEOUT");
    assertThat(calls.get(0).status()).isEqualTo(504);
    assertThat(calls.get(0).detail()).isEqualTo("demo.Greeter/Slow DEADLINE_EXCEEDED");

    TransactionRecord callee =
        awaitOne(
            server,
            t ->
                "GRPC /demo.Greeter/Slow".equals(t.service())
                    && caller.traceId().equals(t.traceId()));
    assertThat(callee.status()).isEqualTo(504);
    assertThat(callee.error()).isTrue();
    assertThat(callee.errorClass()).isEqualTo("grpc.DEADLINE_EXCEEDED");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-AG-084k UNAVAILABLE of a refused connection is CONNECT_FAIL (503) in the step and in the"
          + " external-call statistics; in B a NOT_FOUND status is 404 without error, an INTERNAL"
          + " status 500 with the error class grpc.INTERNAL")
  void unavailableAndStatus() throws Exception {
    String body = call(client, "/api/grpc/unavailable").body();
    assertThat(body).contains("\"code\":\"UNAVAILABLE\"");
    TransactionRecord caller = awaitOne(client, t -> "/api/grpc/unavailable".equals(t.path()));
    List<TransactionRecord.StepRecord> calls =
        caller.steps("HTTP").stream()
            .filter(s -> String.valueOf(s.name()).startsWith("grpc://127.0.0.1:"))
            .toList();
    assertThat(calls).as("steps of %s", caller.steps()).hasSize(1);
    assertThat(calls.get(0).field("failure")).isEqualTo("CONNECT_FAIL");
    assertThat(calls.get(0).status()).isEqualTo(503);
    String refusedHost = calls.get(0).name();
    long deadline = System.nanoTime() + WAIT.toNanos();
    Collected.ExtStat stat = null;
    while (stat == null && System.nanoTime() < deadline) {
      stat =
          client.collected().extStats().orElseThrow().stream()
              .filter(s -> refusedHost.equals(s.host()) && s.connectFails() > 0)
              .findFirst()
              .orElse(null);
      Thread.sleep(500);
    }
    assertThat(stat).as("external-call statistic of %s with connect_fail", refusedHost).isNotNull();

    for (String code : List.of("NOT_FOUND", "INTERNAL")) {
      call(client, "/api/grpc/fail?code=" + code);
      TransactionRecord failCaller =
          awaitOne(
              client,
              t ->
                  "/api/grpc/fail".equals(t.path())
                      && grpcSteps(t).stream()
                          .anyMatch(st -> String.valueOf(st.detail()).endsWith(" " + code)));
      TransactionRecord failed =
          awaitOne(
              server,
              t ->
                  "GRPC /demo.Greeter/Fail".equals(t.service())
                      && failCaller.traceId().equals(t.traceId()));
      if ("NOT_FOUND".equals(code)) {
        assertThat(failed.status()).isEqualTo(404);
        assertThat(failed.error()).isFalse();
        assertThat(failed.errorClass()).isNull();
      } else {
        assertThat(failed.status()).isEqualTo(500);
        assertThat(failed.error()).isTrue();
        assertThat(failed.errorClass()).isEqualTo("grpc.INTERNAL");
        assertThat(failed.errorMessage()).isEqualTo("failed on purpose: INTERNAL");
      }
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-AG-084l the agent instruments the application's io.grpc builders only: its own relocated"
          + " gRPC (the collector session that delivered all of the above) adds no transformed"
          + " class, no transaction and no step")
  void agentOwnGrpcIsNotInstrumented() throws Exception {
    for (RunningApp app : List.of(client, server)) {
      TransformList list = app.transformList();
      List<String> grpc = list.classesOf("grpc");
      System.out.println("[c281-grpc-transformed] " + grpc);
      assertThat(grpc)
          .containsExactlyInAnyOrder(
              "io.grpc.internal.ManagedChannelImplBuilder", "io.grpc.internal.ServerImplBuilder");
      assertThat(list.entries()).noneMatch(e -> e.className().startsWith("io.argos.agent.shaded."));
      for (TransactionRecord tx : app.collected().transactions()) {
        assertThat(String.valueOf(tx.service())).doesNotStartWith("GRPC /argos.");
        for (TransactionRecord.StepRecord step : tx.steps()) {
          assertThat(String.valueOf(step.detail())).doesNotStartWith("argos.v1.");
        }
      }
    }
    assertThat(client.agentLog()).doesNotContain("module grpc disabled");
    assertThat(server.agentLog()).doesNotContain("module grpc disabled");
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** The first shop-grpc combination of {@code -Pagent.e2e}, or null. */
  static String combo() {
    for (String item : System.getProperty("argos.test.e2e", "shop-boot3@21").split(",", -1)) {
      String c = item.strip();
      if (c.startsWith(APP + "@")) {
        return c;
      }
    }
    return null;
  }

  static String required(String name) {
    String value = System.getProperty(name);
    assertThat(value)
        .as("system property %s (set by agent-testing integrationTest)", name)
        .isNotBlank();
    return value;
  }

  private static int freePort() throws IOException {
    try (ServerSocket free = new ServerSocket()) {
      free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      return free.getLocalPort();
    }
  }

  private List<TransactionRecord.StepRecord> grpcSteps(TransactionRecord tx) {
    return tx.steps("HTTP").stream().filter(s -> grpcHost.equals(s.name())).toList();
  }

  private List<String> awaitExtHost(RunningApp app, String host) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    List<String> hosts = List.of();
    while (System.nanoTime() < deadline) {
      hosts =
          app.collected().extStats().orElseThrow().stream().map(Collected.ExtStat::host).toList();
      if (hosts.contains(host)) {
        break;
      }
      Thread.sleep(500);
    }
    return hosts;
  }

  private static HttpResult call(RunningApp app, String path)
      throws IOException, InterruptedException {
    HttpResult result = app.call("GET", path, Map.of());
    assertThat(result.status()).as("GET %s: %s", path, result.body()).isEqualTo(200);
    return result;
  }

  private TransactionRecord awaitOne(RunningApp app, Predicate<TransactionRecord> filter) {
    List<TransactionRecord> found = awaitAtLeast(app, filter, 1);
    return found.get(found.size() - 1);
  }

  private List<TransactionRecord> awaitAtLeast(
      RunningApp app, Predicate<TransactionRecord> filter, int count) {
    Predicate<TransactionRecord> complete = filter.and(GrpcE2eTest::complete);
    List<TransactionRecord> found = app.collected().awaitTransactions(complete, count, WAIT);
    assertThat(found)
        .as("transactions within %s; received %s", WAIT, app.collected().transactions())
        .hasSizeGreaterThanOrEqualTo(count);
    return found;
  }

  /** The profile and the dictionary texts of {@code tx} arrived. */
  static boolean complete(TransactionRecord tx) {
    if (Boolean.TRUE.equals(tx.profileCaptured()) && tx.totalSteps() == null) {
      return false;
    }
    if (tx.service() != null && tx.service().startsWith("#")) {
      return false;
    }
    for (TransactionRecord.StepRecord step : tx.steps()) {
      if (step.name() != null && step.name().startsWith("#")) {
        return false;
      }
    }
    return true;
  }

  /** Keeps both agent logs and consoles in {@code argos.test.reportDir} as c281-grpc-*. */
  private void keepEvidence() {
    String reportDir = System.getProperty("argos.test.reportDir");
    if (reportDir == null || reportDir.isBlank()) {
      return;
    }
    try {
      Path dir = Files.createDirectories(Path.of(reportDir));
      Map<String, RunningApp> sides = new LinkedHashMap<>();
      sides.put("a", client);
      sides.put("b", server);
      for (Map.Entry<String, RunningApp> side : sides.entrySet()) {
        if (side.getValue() == null) {
          continue;
        }
        Files.writeString(
            dir.resolve("c281-grpc-" + side.getKey() + "-agent.log"),
            side.getValue().agentLog(),
            StandardCharsets.UTF_8);
        Files.write(
            dir.resolve("c281-grpc-" + side.getKey() + "-stdout.log"),
            side.getValue().stdoutLines(),
            StandardCharsets.UTF_8);
      }
    } catch (IOException e) {
      System.out.println("[c281-grpc] cannot keep the evidence: " + e);
    }
  }
}
